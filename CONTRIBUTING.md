# Contributing

syncr is licensed under Apache-2.0 (see `LICENSE`). By contributing you agree that your contribution is licensed under the same terms, and you certify the [Developer Certificate of Origin](https://developercertificate.org/) by signing off each commit:

```
git commit -s
```

## Where things are decided

- `ROADMAP.md` is the plan. GitHub issues hold the open work.
- `docs/FORMAT.md` is normative for the repository format, `docs/PROTOCOL.md` for the synchronization rules, `docs/DECISIONS.md` for accepted decisions. A change to protocol, security boundaries, object size, database engine or retention rules updates the relevant document and decision record in the same pull request. In a normative document a requirement on an implementation is written MUST, MUST NOT, SHOULD, SHOULD NOT or MAY, as [RFC 2119](https://datatracker.ietf.org/doc/html/rfc2119) and [RFC 8174](https://datatracker.ietf.org/doc/html/rfc8174) define them; the same words in lowercase are prose and belong nowhere, so write can, might or will instead. `python3 tools/normative.py --check` enforces this in `build` for the eight documents listed in the tool. The decision register is not one of them: it records why a decision was taken, in prose, and the requirement it produced belongs to the document the decision governs.
- Syncany is inspiration only. Do not copy its source into this repository.

## Working on a work package

1. Pick an open issue; every one carries its SYN identifier, dependencies and acceptance criteria. Say in the issue that you are working on it.
2. Branch from `main` as `m<milestone>/syn-<nnn>-<topic>`; one worktree per issue keeps builds isolated.
3. Build with the pinned toolchain: `./gradlew build`. Formatting is enforced (`./gradlew spotlessApply`), warnings are errors, and every module carries a lockfile (`./gradlew resolveAndLockAll --write-locks` after changing dependencies).
4. A pull request states what it delivers, maps the issue's acceptance criteria to tests, says what it leaves out, and carries `Closes #n` when the criteria are met. CI must be green: the Linux build runs on the pull request, and macOS, Windows, the packages and the reproducible-archives job run at night on `main`. For a change specific to macOS or Windows, start **build** by hand on the branch.
5. Security and correctness claims need evidence: a test, a fixture, a measured number or a reviewed document. "Should work" is not evidence.

## Merging into `main`

Once the PR is ready and `build (linux)` passes, select **Merge when ready**.
GitHub tests the PR with the latest `main` and any changes ahead of it in the queue.
It squashes the PR automatically when that build passes. If GitHub removes the PR
from the queue, check the reason on the PR timeline, fix the problem and queue it again.

## Reporting a vulnerability

Until the M9 vulnerability-reporting channel exists, report security issues privately to the repository owner rather than in a public issue.
