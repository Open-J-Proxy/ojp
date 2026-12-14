# Releasing ODBC

The existing **Release to Maven Central & Docker Hub** workflow can also
publish ODBC archives to the same GitHub Release. ODBC uses the exact server
and JDBC release version, including qualifiers such as `-RC1`.

## Choosing a release

| Version | ODBC by default |
|---|---|
| `2.0.0` | Yes: major release |
| `1.2.0` or `1.2.0-RC1` | Yes: feature release or its preview |
| `1.2.1` or `1.2.1-RC1` | No: patch release or its preview |

OJP calls a feature release a *minor* version in
[its version policy](../documents/VERSIONING.md). Check **Skip ODBC archives
for this release** to disable ODBC for an eligible version. This does not
change the Maven or Docker release. Patch releases never publish ODBC.

Select **Dry run** to build and check the archives without publishing them.
For example:

```bash
gh workflow run release.yml -f release_version=2.0.0 -f dry_run=true
gh workflow run release.yml -f release_version=2.0.0 -f dry_run=true -f skip_odbc=true
```

ODBC builds run before Maven or Docker publication. A failed platform build,
missing archive or mismatched version stops the release. A dry run still needs
the normal release workflow's build prerequisites and permissions.

## What is published

One archive is created for each platform:

- Linux: x86_64 and aarch64 (`.tar.gz`), built on Ubuntu 24.04 with glibc.
- macOS: Intel and Apple Silicon (`.tar.gz`), built on macOS 15.
- Windows: x64 and x86 (`.zip`), built on Windows Server 2022.

Each archive contains the driver, XA header, license notices, a dependency
list and vcpkg's SPDX documents for individual dependencies. Windows archives
also include the DSN setup DLL and installation scripts.
The workflow builds gRPC and its dependencies from a pinned vcpkg revision;
the host C/C++ runtime and ODBC Driver Manager remain system prerequisites.
Compatibility with older OS versions, musl/Alpine and Windows ARM64 is not
established. These are **unsigned preview archives**, not signed installers or
notarized macOS packages. The dependency SPDX documents are not a complete
driver SBOM or a provenance attestation.

The workflow checks the extracted library can load, reports the numeric ODBC
driver version and exposes an XA function. On Windows it also loads the setup
DLL and checks its DSN entry points. Linux and macOS restrict exports to ODBC
and OJP XA entry points; Windows still uses automatic symbol export. These
checks do not replace database integration tests or prove compatibility with
every ODBC application.

## Download and install

If the matching [GitHub Release](https://github.com/Open-J-Proxy/ojp/releases)
contains ODBC assets, download the archive for your OS and your
**application's** architecture, along with `SHA256SUMS`. Older releases and
releases where ODBC was skipped do not have these assets. For example, on Linux:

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

The GitHub Release is created before its assets are attached. If an upload
fails, Maven and Docker may already be published. Do not rerun the whole
release blindly: download the six `odbc-*` artifacts from the same Actions run
while they are retained, regenerate `SHA256SUMS` using
`scripts/checksum-odbc-release.py`, and attach the archives and checksum file
to the existing release after verifying the version.
