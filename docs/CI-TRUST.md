# CI trust boundaries

## Routing and approvals

| Trigger | Execution boundary |
| --- | --- |
| Pull request | Treat the checkout and workflow changes as untrusted. Run checks on GitHub-hosted runners with read-only repository access. |
| Merge queue | Check the proposed merge with the current base. See [contribution rules](../CONTRIBUTING.md). |
| Push to `main` | Run the application checks. Documentation changes also trigger the [public documentation workflow](../.github/workflows/public-docs.yml). |
| Manual runs | Check the selected branch, revision and inputs before dispatch. |
| Release tag | Keep signing and publication permissions separate from ordinary builds. See [release verification](DISTRIBUTION.md#verify-before-installing). |

## Publishing documentation

The [builder](../build_public_docs.py) selects guides by filename. The public
repository also exposes Markdown outside this selection. Review examples,
embedded images, comments and link destinations before pushing any change.

Pull requests build the site without deployment credentials. A separate job
uploads generated files from `main` to Cloudflare Pages. Only its deployment
step receives the Pages credentials. Keep that job isolated from pull request
code and review changes to the builder and workflow together.

## Reviewing changes

Pin external actions to reviewed commit IDs. Check new permissions, installation
scripts, downloaded artifacts and the events that can trigger jobs. Disable
checkout credential persistence. Keep signing keys, service credentials and
production data away from untrusted builds.

Use the [public reporting checklist](../CONTRIBUTING.md#public-documentation)
before sharing logs or attachments. For workflow details consult the
[versioned definitions](../.github/workflows/).
