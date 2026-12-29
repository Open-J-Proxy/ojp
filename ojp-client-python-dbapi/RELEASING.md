# Releasing the Python client

The distribution is `ojp-client-python-dbapi` (import name `ojp`). No registry
tokens are needed: publishing uses PyPI trusted publishing with GitHub OIDC.
Build and verification are reusable; publishing is deliberately in each
top-level workflow, not in the reusable workflow.

## One-time setup

1. In GitHub repository **Settings → Environments**, create `pypi` and
   `testpypi` before publishing. Restrict deployment branches to `main` and
   configure required reviewers for standalone publications. If self-review
   is prevented, include a reviewer other than the person who dispatches the
   workflow. Also create `pypi-publish`, restrict it to `main`, and do not add
   required reviewers: integrated main releases have already passed the
   `release` environment approval. Verify protections and bypass settings
   match the project's approval policy. Environments without configured
   protection rules do not provide an approval gate.
2. On [PyPI](https://pypi.org/) and [TestPyPI](https://test.pypi.org/),
   sign in as an authorized project owner. In each registry, add a GitHub
   trusted publisher under the existing project's publishing settings, or
   add a *pending publisher* for a new project. Use the exact values below.
   The project name for a pending publisher is `ojp-client-python-dbapi`.
   Registry accounts and projects are separate; configuring one does not
   configure the other. For a new PyPI project, register the standalone
   `release-python.yml` pending publisher first, then add the `release.yml`
   publisher to the project after its first successful upload.

| Registry | Owner | Repository | Workflow filename | Environment |
|---|---|---|---|---|
| PyPI | `Open-J-Proxy` | `ojp` | `release-python.yml` | `pypi` |
| PyPI | `Open-J-Proxy` | `ojp` | `release.yml` | `pypi-publish` |
| TestPyPI | `Open-J-Proxy` | `ojp` | `release-python.yml` | `testpypi` |

These are filenames, not workflow display names or paths. Add each publisher
separately. The `release.yml` publisher is only needed for the optional
main release integration. Do not register `python-release-build.yml`: it
builds only and has no OIDC permission. See the
[PyPI trusted publisher guide](https://docs.pypi.org/trusted-publishers/adding-a-publisher/).

## Release

Set `[project].version` in `pyproject.toml` to the intended canonical PEP 440
version and merge that change into `main` first. The standalone input must
match it exactly; the workflow never rewrites version metadata. Registry
versions are immutable, so use a new version for each upload. Python and Maven
versions are independent, including in an integrated release.

In **Actions → Release Python client**, select `main`, enter the version and
leave **dry_run** enabled to build and verify without publishing. For a test
publication, disable **dry_run**, select `testpypi`, and approve its environment
job after the build. Verify the TestPyPI project and installation (dependencies
may need the normal PyPI index). For production, explicitly select `pypi`,
disable **dry_run**, and approve the `pypi` environment after the build. Only
`rrobetti` can publish and only from `Open-J-Proxy/ojp`'s `main`; dry runs can
use other refs.

Alternatively, in **Release to Maven Central & Docker Hub**, explicitly select
**Include Python**. The default is off. The build reads the Python version
from `pyproject.toml` at the selected ref, independently of the Maven/ODBC
release version. The Python build and validation finish before the main
`release` job, which waits for approval from its configured environment
reviewers before running (including on dry runs). If `rrobetti` dispatches the
workflow and self-review is prevented, another configured reviewer must
approve it. A main release dry run still builds and verifies Python but never
publishes it. A real release publishes Python to PyPI after the main release
succeeds; the `pypi-publish` environment adds no second approval because the
main release already passed the `release` gate. A Python build or validation
failure stops the main release before it publishes. If PyPI publication later
fails, Maven and Docker may already have been released; investigate and use
the standalone workflow for the same version if it has not already been
uploaded. GitHub artifacts expire after seven days; a standalone retry
rebuilds and tests from the selected ref.

Both distributions are built once, checked with `twine check --strict`, and
installed independently into clean virtual environments outside the checkout.
Their installed metadata, dependencies and unit tests are checked before the
same distributions are uploaded as a workflow artifact for the publish job.
Each installed distribution also runs the existing single-server H2 integration
tests against a locally built OJP server, including transaction and XA tests.
Multinode, mTLS and other database tests run separately in CI. Dry runs perform
these checks but skip every registry publication. No workflow automatically
publishes to a registry on a push or tag.
