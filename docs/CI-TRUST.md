# CI trust boundaries

## Routing and approvals

| Trigger | Who can initiate it | Execution and permissions |
| --- | --- | --- |
| PR opened, updated or reopened | A contributor allowed to propose a change, subject to GitHub fork approval settings | Self-hosted Linux while the repository is private, fresh GitHub-hosted Ubuntu 24.04 once it is public. Only contents read access. Closing the PR cancels the build. |
| Merge group | Maintainer or configured automation enqueues a PR | The same Linux check, routed the same way, on the prospective merge. It compiles without running the tests. The main ruleset requires build (linux) and the queue. |
| Push to main | A merge or an administrator with bypass | Linux, routed the same way, contents read. |
| Manual build and distributions | Write access. Review the exact ref before dispatch. | Self-hosted Linux, Windows and macOS while the repository is private, with hosted overrides for build and distributions. Once it is public these two run hosted, and the drills that need our machines are skipped. Contents read. |
| Nightly | Machine with dispatch rights on main or a maintainer | Calls the trusted suites, routed the same way. Only the failure reporter can write issues. |
| Scheduled storage cleanup | GitHub schedule on default branch or manual dispatch | Hosted Ubuntu, no checkout. Only this job can delete old artifacts. |
| Release | A user or bot able to push a version tag | Hosted packaging and provider tests. Configured native signing jobs require trusted macOS or Windows hosts. Only the publication job on hosted Ubuntu receives contents, pull request and OIDC write permissions. |

Self-hosted runners are persistent machines: code from a PR can leave something behind for the
next jobs. This is accepted while the repository is private, forking is disabled and the owner is
the only collaborator, because the same code reaches those machines anyway once merged. The build,
distributions and nightly workflows read the repository visibility and use hosted machines only
once it is public. A PR can still change its own workflow, so also detach every self-hosted runner
from a public repository. The one exception in the YAML is Windows signing for a release tag, which
needs the machine that holds the key. The workflows cannot see collaborators: before giving anyone else write access, remove the
visibility condition from the runner selector in `build.yml` so that PRs always run hosted.

No in-workflow approval is assumed. The job checks out without credential persistence.
The release checksum step asks the GitHub CLI for credentials for its two git operations.
Actions are pinned by commit. For updates compare upstream changes, inspect permissions and
nested downloads, resolve the new tag to its full commit and rerun the relevant matrix.

## Evidence and administrative boundaries

At the V0.94 review the repository was private, the collaborator API listed one
administrator and the effective branch rules required the Linux check and merge
queue. The jobs API showed the default runner group for trusted Linux, Mac and
Windows builds and desktop packaging. The V0.94 contribution build ran in the
GitHub Actions group on ubuntu-24.04. Check the jobs for the actual SHA with
`gh api repos/fg1nc/syncr/actions/runs/RUN_ID/jobs --jq '.jobs[] | [.name,.runner_group_name,.labels,.conclusion]'`.
Run `python3 -m unittest discover -s tools -p test_workflow_trust.py` for static checks.

The observed groups do not prove network or key isolation. The integration could
not read org runner-group ACLs, private fork policy or default token settings.
An organization admin should verify these in Settings → Actions before admitting
additional contributors. Restrict signing groups to reviewed release workflows
on protected refs. Require approval for external contributions and workflow
edits, deny fork write tokens and secrets, restrict tag creation and prevent
untrusted jobs from reaching private networks. A PR can change its own workflow.
Repository YAML alone cannot enforce the organization boundary. Keep dispatch
rights limited to trusted maintainers. Once PRs run hosted, wait for capacity if the
minutes run out rather than assigning them to persistent runners.
