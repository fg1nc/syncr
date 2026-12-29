#!/usr/bin/env python3
"""Reproducible SYN-004 planning model, using format-v1 framing and provider code.

No credentials or third-party modules are needed. Run --write after changing an
assumption, --check to detect a stale report, or no arguments to print Markdown.
Counts are integers; floating point is used only to display ratios and bytes.
"""
import argparse
from dataclasses import dataclass
from pathlib import Path
import sys

KIB = 1024
MIB = 1024 * KIB
GIB = 1024 * MIB
OVERHEAD = 48
REF_BYTES = 48
ENTRY_BYTES = 56
COMMIT_FIXED = 158
INLINE_ENTRIES = 64
BUCKET = 1000
PAGE_SIZE = 1000
ACTORS = 3
SIZES = (256 * KIB, MIB, 4 * MIB)
HISTORIES = (1000, 10000, 100000)
# Size-class order is the publication order: indivisible tails use next fit.
CORPUS = ((6000, 2 * KIB), (2500, 64 * KIB), (1300, 512 * KIB),
          (190, MIB), (10, 1200 * KIB))
CORPUS_SIZES = tuple(size for count, size in CORPUS for _ in range(count))
PROVIDERS = ("filesystem", "SFTP", "WebDAV", "FTP", "Dropbox")
REPORT = Path(__file__).resolve().parent.parent / "docs" / "COST-MODEL.md"


def ceil_div(n, d):
    if n < 0 or d <= 0:
        raise ValueError("nonnegative numerator and positive denominator required")
    return (n + d - 1) // d


def payload(wire_size):
    if wire_size < 256 * KIB or wire_size > 64 * MIB or wire_size % (64 * KIB):
        raise ValueError("wire size is outside format-v1 limits")
    return wire_size - OVERHEAD


def fmt_bytes(n):
    for unit, divisor in (("GiB", GIB), ("MiB", MIB), ("KiB", KIB)):
        if n >= divisor:
            return f"{n / divisor:,.2f} {unit}"
    return f"{n:,} B"


def distribute(total, actors=ACTORS):
    """Balanced integer histories; never invent fractional or empty actors."""
    if total < 0 or actors <= 0:
        raise ValueError("invalid history")
    q, r = divmod(total, actors)
    return tuple(q + (i < r) for i in range(actors) if q + (i < r))


def bucket_counts(commits):
    """Contiguous seq=1..N, bucket=seq//1000 (bucket zero has 999 slots)."""
    if commits < 0:
        raise ValueError("negative history")
    if not commits:
        return ()
    last_bucket = commits // BUCKET
    return tuple(min(commits, (b + 1) * BUCKET - 1) - max(1, b * BUCKET) + 1
                 for b in range(last_bucket + 1))


def pack_objects(sizes, capacity, packed=True):
    """DATA objects: full P-byte segments plus unsplit tails, in input order."""
    objects = fill = 0
    for size in sizes:
        if size < 0:
            raise ValueError("negative file size")
        full, tail = divmod(size, capacity)
        objects += full
        if not tail:
            continue
        if not packed:
            objects += 1
        else:
            if fill + tail > capacity:
                objects += 1
                fill = 0
            fill += tail
    return objects + bool(fill)


def file_record(segments, capacity, parents=1):
    """RecordCodec: 32-byte path, one vector entry, parents, no attributes.

    47 fixed version bytes, 49 fixed FILE bytes, optional manifest reference.
    ManifestPages currently keeps 64 entries inline, independent of B.
    """
    remaining = max(0, segments - INLINE_ENTRIES)
    pages = ceil_div(remaining, (capacity - 5 - REF_BYTES) // ENTRY_BYTES)
    size = (47 + 32 + 24 + 16 * parents + 49
            + min(segments, INLINE_ENTRIES) * ENTRY_BYTES
            + (REF_BYTES if pages else 0))
    return size, pages


def changeset_pages(records, capacity):
    """Indivisible record leaves plus every interior page, including empty leaf."""
    leaves, used = 1, 5
    for size in records:
        if size > capacity - 5:
            raise ValueError("record does not fit")
        if used + size > capacity:
            leaves += 1
            used = 5
        used += size
    pages, level, depth = leaves, leaves, 1
    fanout = (capacity - 5) // REF_BYTES
    while level > 1:
        depth += 1
        if depth > 3:
            raise ValueError("changeset depth exceeds format-v1 limit")
        level = ceil_div(level, fanout)
        pages += level
    return pages


@dataclass(frozen=True)
class Publication:
    data: int
    manifests: int
    changesets: int
    root_bytes: int
    valid: bool

    @property
    def objects(self):
        return self.data + self.manifests + self.changesets + 1


def publication(wire_size, sizes, packed=True, parents=1):
    capacity = payload(wire_size)
    data = pack_objects(sizes, capacity, packed)
    records, manifests = [], 0
    for size in sizes:
        record, pages = file_record(ceil_div(size, capacity), capacity, parents)
        records.append(record)
        manifests += pages
    root_bytes = COMMIT_FIXED + (data + manifests) * REF_BYTES
    return Publication(data, manifests, changeset_pages(records, capacity),
                       root_bytes, root_bytes <= capacity)


@dataclass(frozen=True)
class Directory:
    files: int = 0
    children: int = 0
    exists: bool = True

    @property
    def entries(self):
        return self.files + self.children


def directories(layout, total, fast=False):
    counts = distribute(total)
    if layout == "flat":
        return [Directory(files=total)]
    if layout == "random prefix":
        prefixes = distribute(total, 256)
        return [Directory(children=len(prefixes)),
                *(Directory(files=n) for n in prefixes)]
    out = [Directory(children=len(counts))]
    if layout == "per actor":
        return out + [Directory(files=n) for n in counts]
    if layout != "actor buckets":
        raise ValueError(layout)
    for count in counts:
        buckets = bucket_counts(count)
        if fast:
            out += [Directory(files=buckets[-1]), Directory(exists=False)]
        else:
            out += [Directory(children=len(buckets)),
                    *(Directory(files=n) for n in buckets)]
    return out


@dataclass(frozen=True)
class ListingCost:
    calls: int
    operations: int
    entries: int
    wire_bytes: int


def listing_cost(provider, dirs, page_size=PAGE_SIZE):
    """Provider list calls, estimated protocol operations and listing transfer.

    Non-Dropbox implementations re-enumerate the whole directory for each page
    of file names; child names are not paginated. Dropbox pages on the server.
    SFTP assumes 128 entries per READDIR response plus an explicit EOF response.
    FTP assumes two control commands and a completion reply per data listing.
    """
    if provider not in PROVIDERS:
        raise ValueError(provider)
    if page_size <= 0:
        raise ValueError("page size must be positive")
    calls = operations = entries = wire = 0
    for directory in dirs:
        n = directory.entries
        pages = max(1, ceil_div(n if provider == "Dropbox" else directory.files, page_size))
        calls += pages
        transferred = n if provider == "Dropbox" else n * pages
        entries += transferred
        if provider == "filesystem":
            operations += pages if directory.exists else 0
        elif provider == "SFTP":
            ops = 4 + ceil_div(n, 128) if directory.exists else 1
            operations += pages * ops
            wire += transferred * 180 + pages * ops * 128
        elif provider == "WebDAV":
            operations += pages
            wire += transferred * 400 + pages * 600
        elif provider == "FTP":
            operations += pages * 3
            wire += transferred * 120 + pages * 256
        else:
            operations += pages
            wire += transferred * 300 + pages * 600
    return ListingCost(calls, operations, entries, wire)


def bootstrap_cost(total, wire_size=MIB, checkpoint=False, tail=50):
    """GET counts before materialization, for one new 2KiB version per commit.

    Count initial bootstrap, one checkpoint for each author and the replay above.
    An author costs its latest checkpoint, the one before it, the last covered
    commit and the pages of the checkpoint.
    Each replay fetches one root, one changeset, and one DATA dependency.
    Retained versions use the same explicit record assumptions as publication.
    """
    if total < 0 or tail < 0:
        raise ValueError("negative bootstrap assumption")
    if not checkpoint:
        return 1 + 3 * total, 0
    tail = min(total, tail)
    covered = total - tail
    if not covered:
        raise ValueError("checkpoint requires covered commits")
    record, _ = file_record(1, payload(wire_size))
    authors = distribute(covered)
    pages = sum(changeset_pages([record] * commits, payload(wire_size)) for commits in authors)
    return 1 + 3 * len(authors) + pages + 3 * tail, pages


def render():
    out = []
    def w(text=""):
        out.append(text)
    w("# Cost model: fixed-size objects and commit discovery")
    w()
    w("Generated by `python3 tools/costmodel.py --write` for SYN-004. "
      "`python3 tools/costmodel.py --check` detects stale output; "
      "`python3 -m unittest discover -s tools -p 'test_costmodel.py'` checks the arithmetic. "
      "These are reproducible planning estimates, not provider latency measurements.")
    w()
    w("## 1. Fixed-size overhead budget")
    w()
    w("Format 1 fixes **B = 1 MiB by default**, and **P = B − 48**. "
      "The 48 bytes are the 24-byte public envelope, 16-byte GCM tag and 8-byte encrypted body header. "
      "No per-member framing is stored inside a DATA pack: its addresses live in manifests. "
      "B is immutable for an existing repository. The alternatives below are comparison points, not a new default.")
    w()
    w("| B | P (bytes) | Fixed overhead | Minimum new nonempty-file publication | Empty file / metadata-only publication | Maximum root dependencies |")
    w("| --- | ---: | ---: | --- | --- | ---: |")
    for size in SIZES:
        w(f"| {fmt_bytes(size)} | {payload(size):,} | {100 * OVERHEAD / size:.4f}% | "
          f"3 objects / {fmt_bytes(3 * size)} | 2 objects / {fmt_bytes(2 * size)} | "
          f"{(payload(size) - COMMIT_FIXED) // REF_BYTES:,} |")
    w()
    w("The three-object minimum is one DATA object, one CHANGESET leaf and one COMMIT root for a "
      "new nonempty file whose record fits. Empty files, directories and tombstones need no DATA object. "
      "Existing-data reuse can also avoid a new DATA upload. Repository creation additionally writes a B-byte bootstrap; "
      "checkpoint, membership and maintenance objects have their own costs. A COMMIT has 158 fixed payload bytes "
      "plus 48 bytes per distinct DATA or MANIFEST dependency. That root must fit P even though the parser's "
      "separate dependency-count limit is larger.")
    w()
    w("## 2. Publication scenarios")
    w()
    w(f"Corpus: {len(CORPUS_SIZES):,} files / {fmt_bytes(sum(CORPUS_SIZES))}: "
      + ", ".join(f"{count:,} × {fmt_bytes(size)}" for count, size in CORPUS) + ". "
      "The size classes are processed in the stated order. Records assume 32 UTF-8 path bytes, one vector entry, "
      "one parent and no attributes (224 bytes for a one-segment file). Actual paths, vectors, parents, attributes "
      "and ordering change the result. Packing follows DataPacker's next-fit rule: a tail never splits across packs. "
      "Counts include 56-byte manifest entries, the current 64-entry inline limit, continuation pages, "
      "5-byte changeset headers, interior pages and the root. No compression, deduplication or segment reuse is assumed.")
    w()
    w("| B | Mode | DATA | MANIFEST | CHANGESET | Objects including root | Stored bytes | Amplification |")
    w("| --- | --- | ---: | ---: | ---: | ---: | --- | ---: |")
    for size in SIZES:
        for packed in (False, True):
            p = publication(size, CORPUS_SIZES, packed)
            if p.valid:
                end = f"{p.objects:,} | {fmt_bytes(p.objects * size)} | {p.objects * size / sum(CORPUS_SIZES):.2f}×"
            else:
                end = "— | root does not fit; split publication | —"
            w(f"| {fmt_bytes(size)} | {'packed' if packed else 'unpacked'} | {p.data:,} | "
              f"{p.manifests:,} | {p.changesets:,} | {end} |")
    w()
    w("Unpacked is a counterfactual for comparison. Failed rows show component counts before the root-fit check; "
      "they are not uploadable commits. The model does not invent commit splitting, which the writer does not provide here.")
    w()
    w("One-byte edits of 2 KiB files, coalesced into one publication (each changed file is captured in full):")
    w()
    w("| B | Changed files | Unpacked objects / bytes | Packed objects / bytes |")
    w("| --- | ---: | --- | --- |")
    for size in SIZES:
        for count in (1, 10, 100):
            costs = [publication(size, [2 * KIB] * count, packed).objects for packed in (False, True)]
            w(f"| {fmt_bytes(size)} | {count} | " + " | ".join(f"{n} / {fmt_bytes(n * size)}" for n in costs) + " |")
    w()
    w("A newly published 4 GiB file:")
    w()
    w("| B | DATA | MANIFEST | CHANGESET | Total objects / bytes |")
    w("| --- | ---: | ---: | ---: | --- |")
    for size in SIZES:
        p = publication(size, [4 * GIB])
        result = f"{p.objects:,} / {fmt_bytes(p.objects * size)}" if p.valid else "root does not fit"
        w(f"| {fmt_bytes(size)} | {p.data:,} | {p.manifests:,} | {p.changesets:,} | {result} |")
    w()
    w("Packing and coalescing materially reduce small-file costs; a single small-file publication still has a 3 MiB "
      "floor at the default B. Larger B lowers large-file request counts but increases this floor. "
      "The default remains 1 MiB; compare throughput, latency and these byte budgets in provider benchmarks before any "
      "future format decision. A 4 GiB publication at 256 KiB is outside the current single-root capacity.")
    w()
    w("## 3. Listing assumptions and implementation")
    w()
    w("A full discovery pass currently lists `commits`, each actor directory, and **every bucket**. "
      "It skips GETs for already indexed/invalid roots, but does not skip their directory listings. "
      "Data objects are fetched by address. The current providers all default to 1,000 entries per page. "
      "Filesystem/SFTP/WebDAV/FTP first enumerate the complete directory, then page its file names locally: "
      "each continuation call repeats that enumeration. Child directories are returned on the first page. "
      "Dropbox uses server pages; both files and child directories consume page entries. "
      "Every page must be drained to discover actors and buckets.")
    w()
    w("| Provider | Operation unit in tables | Listing transfer assumption |")
    w("| --- | --- | --- |")
    w("| filesystem | Directory scans (plus local stat calls, excluded) | 0 network bytes; local I/O still occurs |")
    w("| SFTP | Protocol request/reply pairs, estimated | Per listing: STAT + OPENDIR + ceil(entries/128) READDIR + EOF READDIR + CLOSE; 180 B/entry + 128 B/pair. An absent successor needs only STAT. |")
    w("| WebDAV | HTTP requests | One depth-1 PROPFIND per list call; 400 B/entry + 600 B/request |")
    w("| FTP | Control exchanges, estimated | Three per MLSD/LIST (passive negotiation, listing, completion); 120 B/entry + 256 B/list |")
    w("| Dropbox | HTTP API requests | One list_folder/continue per server page; 300 B/entry + 600 B/request |")
    w()
    w("These byte sizes and SFTP batch size/FTP exchange counts are explicit modeling assumptions, not protocol guarantees. "
      "Sessions are warm; connection setup, authentication, TLS/SSH framing, retries, rate-limit backoff and unrelated "
      "membership/maintenance/recreation work are excluded. Directory stat work is additional on filesystem. "
      "SFTP servers can use smaller READDIR batches; FTP FEAT/fallback can add exchanges. "
      "Dropbox may return shorter pages than the requested limit, so its request counts are page-filled estimates. "
      "No remote monetary prices are assumed.")
    w()
    w("Sequences start at 1, with bucket `seq // 1000`: bucket 0 holds 1–999, bucket 1 holds 1000–1999. "
      "Histories below are distributed across three actors with integer quotient/remainder; empty actors are not invented. "
      "The random-prefix alternative distributes occupied entries over up to 256 prefixes. "
      "A full scan is still history-dependent for every layout.")
    w()
    w("| Layout | Total commits | Directory list calls (non-Dropbox) | Entries re-enumerated (non-Dropbox) | Dropbox requests |")
    w("| --- | ---: | ---: | ---: | ---: |")
    for layout in ("flat", "random prefix", "per actor", "actor buckets"):
        for total in HISTORIES:
            dirs = directories(layout, total)
            local, dropbox = listing_cost("filesystem", dirs), listing_cost("Dropbox", dirs)
            w(f"| {layout} | {total:,} | {local.calls:,} | {local.entries:,} | {dropbox.operations:,} |")
    w()
    w("Flat/per-actor client-side pagination amplifies repeated enumeration beyond a single history scan. "
      "Large flat WebDAV collections may also hit the implementation's 16 MiB response limit and fail before "
      "these hypothetical costs are reached. Prefix sharding limits individual directory size but still scans "
      "every prefix. Actor buckets bound each leaf listing and support future targeted scans.")
    w()
    w("## 4. Current commit poll costs by provider")
    w()
    w("One full commit-namespace pass that finds no unknown roots; **not the entire daemon pull**. "
      "At the nominal 60-second full interval there are 1,440 passes/day; jitter and failures alter that count. "
      "The daemon additionally performs cheap probes and repository-control checks.")
    w()
    w("| Provider | Commits | list() calls | Operations/pass | Listing bytes/pass | Listing bytes/day (60 s) |")
    w("| --- | ---: | ---: | ---: | --- | --- |")
    for provider in PROVIDERS:
        for total in HISTORIES:
            c = listing_cost(provider, directories("actor buckets", total))
            w(f"| {provider} | {total:,} | {c.calls:,} | {c.operations:,} | "
              f"{fmt_bytes(c.wire_bytes)} | {fmt_bytes(c.wire_bytes * 1440)} |")
    w()
    w("The default cheap probe interval is 5 seconds. For A known **remote** actors, "
      "Indexer.changeToken probes `commits`, `membership`, every actor directory and every latest bucket: "
      "**2 + 2A**, or eight calls for A = 3. Own actors are skipped in this probe only. "
      "Unavailable tokens can short-circuit the pass; token granularity and server collection metadata can miss a change, "
      "so probes cannot replace the full scan. With a working token, a change triggers full discovery immediately.")
    w()
    w("A local commit in a folder with both direct devices and a storage is delivered at once, outside this schedule. "
      "That adds no discovery: it costs the check that the repository has not moved to a new epoch, which every publication "
      "makes, plus the reads and writes of the delivery.")
    w()
    w("| Provider | One unchanged probe/wait | Estimated bytes |")
    w("| --- | --- | ---: |")
    w("| filesystem | 8 local stat calls | 0 network B |")
    w("| SFTP | 8 STAT requests | 1,024 B |")
    w("| WebDAV | 8 depth-0 PROPFIND requests when tokens are available | 8,000 B |")
    w("| FTP | 8 MLST requests when supported, warm feature cache | 2,048 B |")
    w("| Dropbox | 1 long-poll request; additionally 1 latest-cursor request on setup/reset | 600 B per request assumed |")
    w()
    w("Dropbox's recursive cursor is currently a **wake-up signal**, not an incremental listing cache: "
      "a change triggers the same full namespace traversal; unchanged waits do not remove periodic scans. "
      "The provider clamps long-poll waits to 30–480 seconds, so the nominal full deadline can be exceeded by a wait. "
      "Do not describe current Dropbox discovery as O(changes), or multiply its wait cost by the five-second probe rate.")
    w()
    w("### Candidate targeted scan, not implemented")
    w()
    w("After complete initial enumeration, a candidate fast pass lists `commits` for new actors, "
      "then each known actor's latest bucket **and its successor**. New actors require catch-up enumeration; "
      "a visible successor must be followed until caught up. Retain a full repair pass at least every nominal 60 seconds "
      "to recover skipped buckets, delayed listings, older missing roots and lost hints. Pending dependencies still need retries. "
      "A sequence high-water mark alone cannot prove completeness under eventual listing.")
    w()
    w("| Provider | Commits | Fast list() calls | Fast operations | Fast listing bytes | Full repair operations |")
    w("| --- | ---: | ---: | ---: | --- | ---: |")
    for provider in PROVIDERS:
        for total in HISTORIES:
            fast = listing_cost(provider, directories("actor buckets", total, fast=True))
            repair = listing_cost(provider, directories("actor buckets", total))
            w(f"| {provider} | {total:,} | {fast.calls:,} | {fast.operations:,} | "
              f"{fmt_bytes(fast.wire_bytes)} | {repair.operations:,} |")
    w()
    w("This no-change case assumes no new actor and an absent successor. It costs **1 + 2A** list calls "
      "at these page sizes, not 1 + A. A latest bucket can contain 1,000 entries (bucket zero at most 999); "
      "the 999→1000 and 1999→2000 transitions need both bucket names. "
      "The fast path is O(A × bucket capacity) in returned entries, while repairs remain O(history) "
      "under bucket sizing. Total sustained discovery is not O(1). A longer repair period reduces bandwidth "
      "only by accepting a longer worst-case discovery delay; it does not provide a correctness proof from newest-bucket listings.")
    w()
    w("## 5. Fresh client and local-state-loss recovery")
    w()
    w("Without a valid checkpoint, C visible commits require at least C root GETs / C×B bytes, "
      "before changesets and dependency checks. These **root-only lower bounds** exclude bootstrap, "
      "membership, listing and file materialization:")
    w()
    w("| Commits | B = 256 KiB | B = 1 MiB | B = 4 MiB |")
    w("| ---: | --- | --- | --- |")
    for total in HISTORIES:
        w(f"| {total:,} | " + " | ".join(fmt_bytes(total * size) for size in SIZES) + " |")
    w()
    w("Every device writes checkpoints of its own history, one after 50 commits. A fresh client lists the "
      "checkpoints of each author, then GETs the latest one, the one before it, the last commit it covers and all "
      "its pages (including manifest continuations). Normal discovery still lists the full commit namespace, then "
      "indexes only commits not covered. If a checkpoint is refused, the older ones of that author are tried, "
      "then its commits are replayed. The 50-commit trigger is an attempt threshold, not a hard upper bound "
      "on the replay tail: failures/offline writers may leave older checkpoints, and each author has its own tail. "
      "Checkpoints are never deleted, so their listing grows with history. Folders with direct devices replay "
      "the commits instead.")
    w()
    w("When the latest checkpoint of each of the A authors is valid, object GETs before materialization are "
      "`1 bootstrap + 2A checkpoint roots + A last covered commits + S snapshot/manifest pages + T tail roots + R tail reads`. "
      "Without a checkpoint they are `1 + C roots + R full-history reads`. "
      "ProviderFetcher has no object cache: dependency validation fetches DATA/MANIFEST objects; changeset "
      "parsing reads changeset and manifest pages, so a replayed manifest page can be fetched twice. "
      "Checkpoint size S depends on **all retained versions/manifests**, not just current heads, and each "
      "checkpoint is complete, not an increment; adopting it "
      "also creates one local commit-log entry per covered commit. Neither metadata bytes nor local rebuild work are constant.")
    w()
    w("Illustrative complete indexing scenario at B = 1 MiB: one unique retained 2 KiB file version per commit, "
      "one DATA object and one changeset leaf per commit, no manifest continuations; all objects readable, "
      "no epoch rotation. Every replayed commit therefore costs three GETs. Compare full replay with the "
      "checkpoints of three authors and T = 50 tail commits in all. The checkpoints store C−50 records with "
      "the 224-byte record assumption above. Include initial bootstrap and discovery of `meta`/`checkpoints`; "
      "exclude membership absence probes, maintenance, connection setup, checkpoint creation and file "
      "materialization. A restored file later needs its DATA bytes again, so this is not a total end-to-end join bill.")
    w()
    w("| Commits | No-checkpoint GETs / object bytes | Snapshot pages | With-checkpoint GETs / object bytes |")
    w("| ---: | --- | ---: | --- |")
    for total in HISTORIES:
        replay, _ = bootstrap_cost(total)
        restored, pages = bootstrap_cost(total, checkpoint=True)
        w(f"| {total:,} | {replay:,} / {fmt_bytes(replay * MIB)} | {pages:,} | {restored:,} / {fmt_bytes(restored * MIB)} |")
    w()
    w("Provider comparison for the 10,000-commit scenario. Object GETs are storage API calls; "
      "SFTP/FTP file transfers need additional size/read/data-channel exchanges depending on buffering and server. "
      "Add the listed object bytes to the listing bytes for the modeled transfer; local storage has no network transfer.")
    w()
    w("| Provider | No-checkpoint listing calls / operations / bytes | No-checkpoint object GETs | With-checkpoint listing calls / operations / bytes | With-checkpoint object GETs |")
    w("| --- | --- | ---: | --- | ---: |")
    for provider in PROVIDERS:
        dirs = directories("actor buckets", 10000)
        replay_dirs = dirs + [Directory(files=1), Directory(exists=False)]
        checkpoints = [Directory(files=count // 50) for count in distribute(10000 - 50)]
        restored_dirs = dirs + [Directory(files=1), Directory(children=len(checkpoints)), *checkpoints]
        replay, restored = listing_cost(provider, replay_dirs), listing_cost(provider, restored_dirs)
        def describe(c):
            return f"{c.calls:,} / {c.operations:,} / {fmt_bytes(c.wire_bytes)}"
        w(f"| {provider} | {describe(replay)} | {bootstrap_cost(10000)[0]:,} | "
          f"{describe(restored)} | {bootstrap_cost(10000, checkpoint=True)[0]:,} |")
    w()
    w("A client that loses its database follows this same recovery path. Eventual listings can require repeated "
      "passes before these visible-object scenarios are complete. Checkpoints save replay GETs but never make "
      "absence evidence for deletion, and never replace repair enumeration.")
    w()
    w("## 6. Source anchors and benchmark handoff")
    w()
    w("Wire arithmetic: [FORMAT.md](FORMAT.md), `WireSize`, `RecordCodec`, `DataPacker`, `ManifestPages`, "
      "`Changeset` and `Commit` in the crypto/format modules. Discovery: `Indexer.actors`, "
      "`Indexer.commitSequences`, `Indexer.changeToken`, `RemoteSync.Settings.defaults`, "
      "`Checkpoints.adoptIfFresh/adoptMissing`, `RepositoryReader.dependenciesComplete` and each provider's `list` implementation. "
      "The model encodes their current policy; its tests pin boundary arithmetic and the report freshness.")
    w()
    w("Benchmark each provider family with warm and cold sessions: count actual requests, bytes, latency, "
      "server page sizes, fresh-client reads and a delayed old-bucket listing. Compare the 1 MiB default "
      "against 256 KiB/4 MiB only where the commit root fits. Keep production defaults until measurements "
      "justify a separate format/repository decision. These model results require no live provider credentials.")
    w()
    w("Measured, on the filesystem backend behind a counting provider: "
      "[SYN-029](probes/SYN-029.md) and its [evidence](evidence/benchmark-2026-09-19.json). "
      "The tables count objects written. Publication also reads back new dependencies. "
      "Ordinary backend edits can reuse authenticated segments of the latest version of the file that the same device published, "
      "after reading them from the provider. On the [64 MiB one-byte edit](probes/SYN-029.md#segment-reuse), "
      "that means 4 PUTs and 68 GETs. A complete replacement can pay for comparisons "
      "without saving any writes. A cold restore now shares packed objects across members "
      "within one restore pass. The model omits these additional reads and savings.")
    return "\n".join(out) + "\n"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--write", action="store_true", help="regenerate docs/COST-MODEL.md")
    mode.add_argument("--check", action="store_true", help="fail if docs/COST-MODEL.md is stale")
    args = parser.parse_args(argv)
    document = render()
    if args.write:
        REPORT.write_text(document, encoding="utf-8")
        print(f"wrote {REPORT}")
    elif args.check:
        if not REPORT.exists() or REPORT.read_text(encoding="utf-8") != document:
            print("docs/COST-MODEL.md is stale; run python3 tools/costmodel.py --write", file=sys.stderr)
            return 1
        print("docs/COST-MODEL.md is current")
    else:
        sys.stdout.write(document)
    return 0


if __name__ == "__main__":
    sys.exit(main())
