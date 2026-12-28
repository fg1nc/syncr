#!/usr/bin/env python3
"""Hold the normative documents to RFC 2119 keywords, as updated by RFC 8174.

A requirement on an implementation is written MUST, MUST NOT, SHOULD, SHOULD NOT
or MAY. Anywhere else those words are ordinary prose and must not appear: a
possibility is "can" or "might", a plan is "will". RFC 8174 gives the lowercase
word no meaning, so leaving it in place is exactly what hides the uppercase ones.

Run --report while converting a document, --check in CI. A line that genuinely
quotes someone else's wording is exempted by putting <!-- normative: ignore -->
on the line before it; the exemption is per line, never per file.
"""
import argparse
import re
import sys
from pathlib import Path

DOCS = Path(__file__).resolve().parent.parent / "docs"

# Documents that state what an implementation owes. Guides and reports describe
# what happens rather than what is required, and stay out; so does DECISIONS.md,
# which records why a decision was taken, in prose, while the requirement it
# produced belongs to the document the decision governs.
NORMATIVE = ("FORMAT.md", "LOCAL-STATE.md", "P2P.md", "PROTOCOL.md", "RELAY.md",
             "SECURITY.md", "STATE-MACHINES.md", "STORAGE-PLUGINS.md")

# syncr's whole keyword vocabulary. BCP 14 also defines SHALL, REQUIRED,
# RECOMMENDED and OPTIONAL; a document using two spellings of one requirement
# level invites a reader to hunt for a distinction that is not there.
KEYWORDS = ("MUST NOT", "MUST", "SHOULD NOT", "SHOULD", "MAY")
UNUSED = ("REQUIRED", "NOT RECOMMENDED", "RECOMMENDED", "OPTIONAL")

BOILERPLATE = """\
> The key words **MUST**, **MUST NOT**, **SHOULD**, **SHOULD NOT** and **MAY** in this
> document are to be interpreted as described in BCP 14
> ([RFC 2119](https://datatracker.ietf.org/doc/html/rfc2119),
> [RFC 8174](https://datatracker.ietf.org/doc/html/rfc8174)) when, and only when, they
> appear in all capitals. They bind an implementation; the same words in lowercase are
> ordinary prose and carry no requirement.
"""

IGNORE = "<!-- normative: ignore -->"
MODALS = re.compile(r"\b(must|shall|should|may)(\s+not)?\b", re.IGNORECASE)
UNUSED_KEYWORDS = re.compile(r"\b(" + "|".join(UNUSED) + r")\b")
UPPERCASE_KEYWORD = re.compile(r"\b(" + "|".join(KEYWORDS) + r")\b")
FENCE = re.compile(r"^\s{0,3}(```|~~~)")
CODE_SPAN = re.compile(r"`[^`]*`")
LINK_TARGET = re.compile(r"\]\([^)]*\)")


def scannable(lines):
    """Yield (number, text) for prose only: fenced blocks, code spans, link
    targets and exempted lines hold wording this repository does not own."""
    fenced = False
    exempt = False
    for number, raw in enumerate(lines, start=1):
        if FENCE.match(raw):
            fenced = not fenced
            continue
        if fenced:
            continue
        if raw.strip() == IGNORE:
            exempt = True
            continue
        if exempt:
            exempt = False
            continue
        text = LINK_TARGET.sub("]()", CODE_SPAN.sub("``", raw))
        yield number, text.rstrip("\n")


def sentence(text, start, end):
    """The offending words with enough of the line to recognize them."""
    left = max(0, start - 40)
    right = min(len(text), end + 40)
    return ("…" if left else "") + text[left:right].strip() + ("…" if right < len(text) else "")


def violations(document, text, normative):
    """Every keyword problem in one document, worst first in file order."""
    lines = text.splitlines(keepends=True)
    found = []
    has_boilerplate = normalized(BOILERPLATE) in normalized(text)
    for number, line in scannable(lines):
        if normative:
            for match in UNUSED_KEYWORDS.finditer(line):
                found.append((number, f"{match.group(0)} is not one of syncr's keywords; "
                                      "write MUST, MUST NOT, SHOULD, SHOULD NOT or MAY",
                              sentence(line, match.start(), match.end())))
        for match in MODALS.finditer(line):
            word = match.group(0)
            canonical = " ".join(word.split()).upper()
            if word == word.upper() and canonical in KEYWORDS:
                if not has_boilerplate:
                    found.append((number, f"{word} is used as a keyword but {document} carries no "
                                          "RFC 2119 boilerplate; add it or lowercase the word",
                                  sentence(line, match.start(), match.end())))
                continue
            if not normative:
                continue
            if canonical in ("SHALL", "SHALL NOT"):
                advice = "write MUST or MUST NOT; syncr uses one spelling per requirement level"
            elif canonical == "MAY NOT":
                advice = "'may not' reads as both prohibition and possibility; write MUST NOT, or reword"
            else:
                # RFC 8174: only all capitals bind, so a capitalized sentence
                # opening is prose exactly like a lowercase one.
                advice = f"write {canonical} for a requirement, or reword it as can, might or will"
            found.append((number, f"'{word}': {advice}", sentence(line, match.start(), match.end())))
    if normative and not has_boilerplate:
        found.insert(0, (1, f"{document} is normative and carries no RFC 2119 boilerplate; "
                            "run python3 tools/normative.py --boilerplate", ""))
    return found


def normalized(text):
    return " ".join(text.split())


def documents():
    """Every document to read: the normative ones, and the rest because an
    uppercase keyword outside them means the list has fallen behind."""
    return sorted(DOCS.glob("*.md"), key=lambda path: (path.name not in NORMATIVE, path.name))


def scan():
    problems = []
    for path in documents():
        text = path.read_text(encoding="utf-8")
        normative = path.name in NORMATIVE
        if not normative and not UPPERCASE_KEYWORD.search(text):
            continue
        for number, reason, excerpt in violations(path.name, text, normative):
            problems.append((path.name, number, reason, excerpt))
    return problems


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true",
                      help="fail if a normative document breaks the keyword rules")
    mode.add_argument("--report", action="store_true",
                      help="list the same occurrences without failing")
    mode.add_argument("--boilerplate", action="store_true",
                      help="print the block every normative document carries")
    args = parser.parse_args(argv)
    if args.boilerplate:
        sys.stdout.write(BOILERPLATE)
        return 0
    problems = scan()
    for document, number, reason, excerpt in problems:
        stream = sys.stderr if args.check else sys.stdout
        print(f"docs/{document}:{number}: {reason}", file=stream)
        if excerpt:
            print(f"    {excerpt}", file=stream)
    if args.check:
        if problems:
            print(f"{len(problems)} keyword problems; every one is an edit, not a suppression",
                  file=sys.stderr)
            return 1
        plural = "" if len(NORMATIVE) == 1 else "s"
        print(f"RFC 2119 keywords are used correctly in {len(NORMATIVE)} "
              f"normative document{plural}")
    elif not problems:
        print("no keyword problems")
    return 0


if __name__ == "__main__":
    sys.exit(main())
