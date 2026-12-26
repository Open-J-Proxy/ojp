# Releasing ODBC

ODBC binaries are published to the separate
[ojp-odbc-releases repository](https://github.com/Open-J-Proxy/ojp-odbc-releases),
using the same version as the Java release, including qualifiers such as
`-RC1`. The **Release ODBC** workflow can be run on its own or called by the
**Release to Maven Central & Docker Hub** workflow.

## Choosing a release

| Version | ODBC release |
|---|---|
| `2.0.0` | Yes: major release |
| `1.2.0` or `1.2.0-RC1` | Yes: feature release or its preview |
| `1.2.1` or `1.2.1-RC1` | No: patch release or its preview |

OJP calls a feature release a *minor* version in
[its version policy](../documents/VERSIONING.md). Patch versions are not
eligible for ODBC archives.

To publish ODBC with a Java/server release, select **Release ODBC to ojp-odbc-releases** in
the main release workflow. It passes the exact version calculated for the Java
artifacts. Select **Dry run** there to build and verify ODBC without publishing.
The Java/server release completes first. If ODBC publishing then fails, rerun
**Release ODBC** for that version; the Java artifacts will not be published a
second time.

To publish ODBC separately, run **Actions → Release ODBC → Run workflow** and
select a branch. Leave the version blank to use the root POM version, removing
only a trailing `-SNAPSHOT`; a committed stable version or qualifier is used
as-is. Alternatively, provide a release version explicitly. Select **Dry
run** to build and verify the archives without publishing. For example:

```bash
gh workflow run release-odbc.yml -f version=2.0.0 -f dry_run=true
```

For a standalone release with a blank version, only after the build,
verification and publication succeed, the workflow advances Maven POMs to
the next development SNAPSHOT and pushes a commit. On `main`, `X.Y.0` advances
to `X.(Y+1).0-SNAPSHOT`; otherwise the patch advances, including on LTS
branches. A committed prerelease uses its numeric base for this calculation.
Explicit versions, dry runs and calls from another workflow never advance
source versions. Patch releases remain ineligible for ODBC publication.

The branch must still point at the commit that started the run. If it changes,
or the version commit cannot be pushed, the published release remains in
place and the workflow fails; reconcile the branch and advance the POMs
manually. The push uses `RELEASE_TOKEN` when set, otherwise `GITHUB_TOKEN`;
the chosen credential needs branch write access (and the repository's Actions
default token permissions must allow writes when using the fallback).

Only `rrobetti` can start the workflow. A standalone non-dry run requires
approval through the `release` environment before the ODBC build starts.
For a combined release, the main workflow's approval also authorizes ODBC
publication; there is no second approval after the archives are built.
Dry runs do not require ODBC approval. A failed platform build, missing archive
or mismatched version prevents publication.

The standalone approval job is intentionally skipped for combined releases and
dry runs. Build, verification and publishing use explicit dependency-result
checks so this skip does not skip the rest of the release. Failed validation,
failed builds or cancellation still block publication.

The combined-release exception trusts the main release workflow to complete
its protected `release` job before calling ODBC. Protect changes to that
workflow and its release branches: changing its job dependencies could bypass
that approval. Approval happens before the archives are built, so reviewers
cannot inspect those archives before authorizing publication.

## Publishing access setup

The workflow needs a credential that can create releases and upload assets to
`Open-J-Proxy/ojp-odbc-releases`:

1. Initialize the destination repository with a README and a default branch.
   The workflow creates version tags/releases there; no release needs to be
   created manually.
2. Create a fine-grained personal access token owned by `rrobetti`, with
   resource owner **Open-J-Proxy**, repository access limited to
   `ojp-odbc-releases`, and **Contents: Read and write** permission. This
   permission is used by GitHub's Releases API to create releases and upload
   their assets. If organization policy requires approval for fine-grained
   tokens, approve it before use.
3. In the **ojp** repository, open **Settings → Secrets and variables →
   Actions → New repository secret**. Name it `ODBC_RELEASES_TOKEN` and paste
   the token value. Do not put the token in workflow inputs or commit it.

The ODBC workflow uses this token only for the destination repository. Dry
runs do not require it. The main release's existing `RELEASE_TOKEN` is not
used for ODBC publishing, but can push the standalone next-version commit.

## What is published

One archive is created for each platform:

- Linux: x86_64 and aarch64 (`.tar.gz`), built on Ubuntu 24.04 with glibc.
- macOS: Intel and Apple Silicon (`.tar.gz`), built on macOS 15.
- Windows: x64 and x86 (`.zip`), built on Windows Server 2022.

Each archive contains the driver, XA header, license notices, a dependency
list and vcpkg's SPDX documents for individual dependencies. Windows archives
also include the DSN setup DLL and installation scripts.
The workflow builds gRPC and its dependencies from a pinned vcpkg revision;
only Release libraries are built. On Windows, host tools use the
`x64-windows-static` triplet so the x64 driver reuses those libraries instead
of building another copy. The x86 driver still needs separate target libraries.
Dependency binaries are cached by runner image, platform and build configuration;
vcpkg checks package ABI compatibility before reuse. The cache is saved before
compiling the driver, so a driver build failure does not discard it. Cold
builds still compile dependencies from source.

The host C/C++ runtime and ODBC Driver Manager remain system prerequisites.
Compatibility with older OS versions, musl/Alpine and Windows ARM64 is not
established. These are **unsigned preview archives**, not signed installers or
notarized macOS packages. The dependency SPDX documents are not a complete
driver SBOM or a provenance attestation.

The workflow checks the extracted library can load, reports the numeric ODBC
driver version and exposes an XA function. On Windows it also loads the setup
DLL and checks its DSN entry points. Linux and macOS restrict exports to ODBC
and OJP XA entry points; Windows still uses automatic symbol export. These
restrictions apply to non-test builds; test-enabled builds keep generated
gRPC/protobuf symbols visible for the in-process parameter-service test. These
checks do not replace database integration tests or prove compatibility with
every ODBC application.

## Download and install

Download the archive from the
[ODBC releases page](https://github.com/Open-J-Proxy/ojp-odbc-releases/releases)
for your OS and your
**application's** architecture, along with `SHA256SUMS`. Older releases and
versions that are not major or feature releases do not have ODBC assets. For
example, on Linux:

```bash
grep 'ojp-odbc-1.2.0-linux-x86_64.tar.gz$' SHA256SUMS | sha256sum -c -
tar -xzf ojp-odbc-1.2.0-linux-x86_64.tar.gz
```

On macOS use `shasum -a 256 -c` instead of `sha256sum -c`. On Windows use
`Get-FileHash -Algorithm SHA256 <archive>` and compare it with `SHA256SUMS`.
Extract the zip, open PowerShell as Administrator in the extracted directory,
and install the appropriate architecture:

```powershell
.\install.ps1 -SourceDir64 .
# For a 32-bit application instead: .\install.ps1 -SourceDir86 .
```

On Linux or macOS, install unixODBC and register the extracted library as
`OJP`; see [registration and connection examples](README.md#register-the-installed-driver).
Keep the extracted library at the registered path.

## If upload fails

If the destination release exists but an asset upload failed, rerun **Release
ODBC** for the same version. The workflow verifies the complete archive set
and replaces same-named assets on the existing release. This does not rerun
the Maven or Docker release. Supply the version explicitly to avoid advancing
the source version during a retry.
