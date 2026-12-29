# OJP Release Process

This document describes the automated one-click release process for all OJP modules and
the manual steps still required when the automated workflow cannot be used.

> **Releasing 1.0.0 GA?** Use the dedicated runbook:
> [`RELEASE_1_0_0.md`](RELEASE_1_0_0.md). It covers the recommended Release Candidate
> (RC) strategy, pre-release checklist, manual fallback steps, LTS branch setup, and
> rollback guidance specific to the first GA release.

---

## Table of Contents

1. [Overview](#overview)
2. [Prerequisites & One-Time Setup](#prerequisites--one-time-setup)
   - [Sonatype Central Account](#1-sonatype-central-account)
   - [GPG Signing Key](#2-gpg-signing-key)
   - [Docker Hub Access Token](#3-docker-hub-access-token)
   - [GitHub Secrets](#4-github-secrets)
   - [Optional Maven Central cache](#optional-maven-central-cache)
   - [Branch Protection](#5-branch-protection)
3. [Automated Release (GitHub Workflow)](#automated-release-github-workflow)
   - [How to Trigger](#how-to-trigger)
   - [What the Workflow Does](#what-the-workflow-does)
   - [How Automated Deployments Work](#how-automated-deployments-work)
   - [Version Scheme](#version-scheme)
   - [Dry Run Mode](#dry-run-mode)
4. [Manual Release Process](#manual-release-process)
5. [Maven Central Integration Guide](#maven-central-integration-guide)
   - [Namespace Registration](#namespace-registration)
   - [Credentials](#credentials)
   - [Required Artifacts](#required-artifacts)
   - [The Release Profile](#the-release-profile)
6. [Post-Release Checklist](#post-release-checklist)
7. [Troubleshooting](#troubleshooting)
8. [Suggestions for Future Improvements](#suggestions-for-future-improvements)

---

## Overview

OJP uses a **single-repo multi-module Maven build** containing the following publishable modules:

| Module | Published to | Notes |
|--------|-------------|-------|
| `ojp-parent` (root `pom.xml`) | Maven Central | Parent POM |
| `ojp-grpc-commons` | Maven Central | Shared gRPC types |
| `ojp-jdbc-driver` | Maven Central | Shaded fat JAR |
| `ojp-datasource-api` | Maven Central | SPI abstraction |
| `ojp-datasource-hikari` | Maven Central | HikariCP provider |
| `ojp-datasource-dbcp` | Maven Central | Apache DBCP provider |
| `ojp-xa-pool-commons` | Maven Central | XA pool utilities |
| `ojp-testcontainers` | Maven Central | Test helpers |
| `spring-boot-starter-ojp` | Maven Central | Spring Boot auto-config |
| `ojp-server` | Maven Central + Docker Hub | Executable JAR to Maven Central, Docker image to Docker Hub |

The release workflow lives at `.github/workflows/release.yml`.

Approve the `release` environment once as `rrobetti`. Selected Maven Central
and Docker releases publish in that approved job; selected ODBC and Node child
workflows run only after it succeeds and do not request another review. Standalone ODBC and Node
releases retain their own approval gates. Integrated Node releases use the
unprotected `release-publish` environment for npm OIDC; configure it and update
both packages' main-release trusted publishers as described in
[Releasing the Node client](../../ojp-node-driver/RELEASING.md#one-time-registry-setup).

Before publishing, the release workflow runs H2 in-memory CRUD integration
tests against the generated server JAR and each of the standard, `-slim`, and
`-full` images. A JDBC-only release runs the JDBC tests; a release including
Node, ODBC, or Docker runs the selected smoke tests for every client. The
standalone Node and ODBC workflows run only their respective client tests.
The standalone Docker workflow runs every client test. Any failure blocks
publication. These smoke tests do not replace database-specific integration
testing. The Maven deployment restores the tested server JAR and checks its
SHA-256 before deployment, so packaging cannot silently replace it after the
gate. Logs and test reports are retained as workflow artifacts.

ODBC releases use the same version as the server and JDBC driver and are
published to the separate
[ojp-odbc-releases repository](https://github.com/Open-J-Proxy/ojp-odbc-releases).
Under the [versioning policy](../VERSIONING.md), major and feature releases
have a zero patch number (for example `2.0.0` and `1.2.0`); patch releases such
as `1.2.1` are bug-fix releases and are not eligible. Select **Release ODBC to
ojp-odbc-releases** to call the separate ODBC workflow with the Java release
version. See
[Releasing ODBC](../../ojp-client-cpp-odbc/RELEASING.md) for authorization,
credential setup, platforms, verification and installation details.

The workflow builds Slim and Full from the same server artifact and validates
both before publishing to Docker Hub. The unsuffixed version and `-slim` tags
refer to Slim; `-full` refers to Full. Only non-LTS GA releases move `latest`,
`slim`, and `full`; pre-releases never move them. Image validation reports
module inventories, runtime and image sizes, startup and external SPI
compatibility. A failed variant blocks publication. See
[image variants](../configuration/DOCKER_DEPLOYMENT.md#image-variants).
The separately dispatched Docker build reserves `slim` and `full`; its
`latest` input is allowed only for a stable POM version on `main` and updates
all three stable aliases. Use a versioned tag for snapshot or pre-release
builds.

The main `ojp-server-<version>.jar` is an executable JAR with its runtime
dependencies and merged service-provider registrations. JDBC drivers remain
external in `ojp-libs/`. Before deployment, it must pass
`scripts/test-server-artifact.py`, which checks its manifest, dependencies and
service registrations, then starts it using `java -jar` in an isolated
directory with a 45-second startup timeout.

Version 1.0.4 published a thin main JAR without a `Main-Class`;
use the `-shaded.jar` artifact for that version. Published Maven Central
versions cannot be overwritten; the corrected main artifact requires a new release.

---

## Prerequisites & One-Time Setup

Configure the credentials for each selected destination before its first automated release.

### 1. Sonatype Central Account

1. Register at <https://central.sonatype.com/> using the organization's account.
2. **Verify the namespace** `org.openjproxy`:
   - Go to **Publishing** → **Namespaces** → **Add Namespace**.
   - Enter `org.openjproxy`.
   - Sonatype will ask you to add a DNS TXT record or create a GitHub repository
     under the matching organization to prove ownership.
   - For GitHub verification: create (or confirm) the repo
     `https://github.com/openjproxy/OSSRH-XXXXXX` with the token Sonatype provides.
3. Once verified, generate a **User Token** (not your login credentials!):
   - Account menu → **Generate User Token**.
   - Save the **username** and **password** shown — these are the `SONATYPE_USERNAME`
     and `SONATYPE_PASSWORD` secrets.

> **Important:** The token username looks like a UUID (e.g. `a1b2c3d4`),
> not your email address. Always use the token, never your real credentials.

### 2. GPG Signing Key

Maven Central requires all artifacts to be signed with a GPG key.

```bash
# 1. Generate a new RSA-4096 key (or use an existing one)
gpg --full-generate-key
#    Kind: RSA and RSA
#    Size: 4096
#    Expiry: 2y (recommended)
#    Name / Email: OJP Release <release@openjproxy.org>

# 2. List your key to get the KEY_ID (last 8 hex chars of the fingerprint)
gpg --list-secret-keys --keyid-format=long
# Example output: sec   rsa4096/AABBCCDD11223344

# 3. Upload the public key to a key server so Maven Central can verify signatures
gpg --keyserver keyserver.ubuntu.com --send-keys AABBCCDD11223344
gpg --keyserver keys.openpgp.org    --send-keys AABBCCDD11223344

# 4. Export the private key in ASCII-armor format for the GitHub secret
gpg --armor --export-secret-keys AABBCCDD11223344 > ojp-release-key.asc
# The content of ojp-release-key.asc is the value of the GPG_PRIVATE_KEY secret.
# Delete this file after storing the secret.
rm ojp-release-key.asc
```

> **Key security:** The private key never leaves the GitHub Actions runner. The
> exported ASCII armor is stored as an encrypted GitHub secret and imported
> into the runner's ephemeral GPG keyring by `actions/setup-java@v4`.

### 3. Docker Hub Access Token

1. Log in to <https://hub.docker.com/> with the `rrobetti` account.
2. Go to **Account Settings → Security → Access Tokens → New Access Token**.
3. Name it `ojp-release-ci`, grant **Read, Write, Delete** permissions.
4. Copy the generated token — this is the `DOCKERHUB_TOKEN` secret.

### 4. GitHub Secrets

Navigate to the OJP repository → **Settings → Secrets and variables → Actions**
and add the following **Repository secrets**:

| Secret name | Description |
|-------------|-------------|
| `SONATYPE_USERNAME` | Sonatype Central user-token username |
| `SONATYPE_PASSWORD` | Sonatype Central user-token password |
| `GPG_PRIVATE_KEY` | ASCII-armored GPG private key (full `-----BEGIN PGP PRIVATE KEY BLOCK-----` content) |
| `GPG_PASSPHRASE` | Passphrase for the GPG key |
| `DOCKERHUB_USER` | Docker Hub username (`rrobetti`) |
| `DOCKERHUB_TOKEN` | Docker Hub access token |
| `RELEASE_TOKEN` | (Recommended) A Personal Access Token (PAT) with `repo` and `workflow` scopes, used to push commits (including workflow updates) and tags. Its owner must be allowed by branch and tag rulesets. If omitted, `GITHUB_TOKEN` is used, which cannot push workflow changes and may be blocked by protection rules. |
| `ODBC_RELEASES_TOKEN` | Required only when publishing ODBC: fine-grained PAT restricted to `Open-J-Proxy/ojp-odbc-releases`, with **Contents: Read and write** permission. See [ODBC release access setup](../../ojp-client-cpp-odbc/RELEASING.md#publishing-access-setup). |

### Optional Maven Central cache

CI jobs can use the private Maven Central mirror at
`https://maven-cache.openjproxy.org/central`. Configure the repository Actions
secrets `MAVEN_CACHE_USER` and `MAVEN_CACHE_TOKEN` for HTTP Basic authentication.
The mirror only replaces Maven repository `central`; other repositories and
existing Maven dependency caches are unchanged. The release workflow does not
use the mirror: dependency resolution and publishing use Maven Central as before.

Only push or manually dispatched runs on `main` or an `lts/*` branch use the
mirror. Pull requests, including fork pull requests, use Maven Central directly
without credentials.
Set the repository Actions variable `MAVEN_CACHE_DISABLED` to `true` to disable
the mirror globally; missing credentials also select direct Central access.

Before Maven runs, the workflow checks the mirror using the configured
credentials. An unavailable mirror or failed authentication selects Central for
that job. The log identifies the mode as **Private Maven Central mirror**,
**Direct Maven Central**, or **Fallback to Maven Central**. Maven builds and
tests are not retried as part of this fallback. If the mirror fails after the
check, the build fails normally; fix the mirror or disable it and rerun the job.
If fallback is unexpected, check mirror availability, authentication and both
secret values without printing them.

### 5. Branch Protection

If `main` has branch-protection rules that require pull-request reviews, the
release workflow cannot directly push the version-bump commit to `main` using
`GITHUB_TOKEN`.

**Recommended options (pick one):**

- **Option A — PAT bypass:** Create the `RELEASE_TOKEN` PAT (see above) owned by
  an account that has "bypass branch protection" permissions.
- **Option B — Allow bot pushes:** In branch protection, add
  `github-actions[bot]` to the bypass list.
- **Option C — Release branch:** Modify the workflow to push changes to a
  `release/vX.Y.Z` branch and open a PR automatically (more process, more safety).

---

## Automated Release (GitHub Workflow)

### How to Trigger

1. On GitHub, go to **Actions → Release to Maven Central & Docker Hub**.
2. Click **Run workflow** (top-right of the workflow list).
3. Check the destinations to publish: **Release JDBC to Maven Central**,
   **Release images to Docker Hub**, **Release ODBC to ojp-odbc-releases**,
   and/or **Release OJP node client to NPM**. All are unchecked by default.
4. Leave **Dry run** unchecked for a real release, or check it for a test run.
5. Click **Run workflow** to start.

Even with all destinations unchecked, a non-dry run creates a GitHub Release
and tag and, without a version override, advances development versions.
The Maven Central option publishes all Maven modules, including the JDBC driver
and server. API callers must use `release_maven_central: true`; the old
`skip_maven_central` input is no longer supported.

### What the Workflow Does

```
1. AUTHORIZE AND PLAN
   Approve the release; check branch/tag write access, version rules,
   selected destination credentials, and the optional ODBC version.
                              |
                              v
2. BUILD AND CHECK ARTIFACTS
   Run release-logic tests; use Java 25 to build Maven modules, the executable
   server JAR, and Docker images. Check the JAR manifest/dependencies/services
   and startup; check image contents, startup, and compatibility.
                              |
                              v
3. RUN THE H2 CLIENT GATE
   Validate H2 fixtures and run CRUD integration tests against the server JAR
   and standard, slim, and full images. Test JDBC alone, or all nine clients
   when Node, ODBC, or Docker is selected. Any failure blocks publication.
   Record the JAR checksum and retain test reports/logs.
                              |
                              v
4. PUBLISH SELECTED RELEASES
   Publish Maven artifacts and/or tested Docker images. Verify the preserved
   server JAR checksum during Maven packaging. Create the tag and GitHub
   Release, then run selected Node and ODBC release workflows and their
   package/archive checks.
                              |
                              v
5. FINALIZE
   After every selected release succeeds, confirm the branch has not moved
   and advance development versions. Dry runs skip publication and pushes.
```

Detailed steps in the workflow file: `.github/workflows/release.yml`.

Both startup gates run in dry-run mode as well. A build or startup failure stops
the release before Maven Central deployment or Docker image pushes. The image
check uses the locally built image without pulling, its default entrypoint and
bundled drivers, and an isolated container with a randomly assigned localhost
port. It requires the startup-complete message and a reachable server port within
60 seconds, reports container logs on failure, and removes the test container.
The image is not rebuilt between testing and pushing.

For a full release, the first check after checkout and Git identity setup is a
**real dummy push**, not `git push --dry-run`: it atomically pushes an empty commit
to the selected branch and an annotated temporary tag named
`v0.0.0-release-preflight-<run-id>-<attempt>`. It then deletes the temporary tag.
The empty commit remains on the branch (with `[skip ci]`); no files are changed
and no branch history is rewritten. A rejected branch push, tag push, or tag
cleanup stops the job before Java setup, builds, or publishing. Dry runs skip
this check and do not modify remote Git refs.

The token needs permission to create and delete the temporary tag as well as
push to the release branch. A temporary tag cannot prove access to every
version-specific tag rule, and permissions can change during a run. The release
tag is pushed before the development-version commit. If the branch changes
during publication, the final update fails rather than overwriting those changes.

All Maven commands in the release job use the committed Maven Wrapper (`./mvnw`),
pinned to Maven 3.9.16, with Java 25. If Central deployment fails, the workflow
prints the Maven version and lists `target/central-publishing/central-bundle.zip`
when present. Check for versioned POMs and stray artifact-level metadata in that list.

### How Automated Deployments Work

An automated release is a small sequence of safe steps:

1. The workflow checks that Git writes are allowed and chooses the release version.
2. It builds and tests the code, creates the versioned artifacts, and publishes
   Maven Central, Docker Hub, npm, and/or ODBC only after the earlier checks pass.
3. It creates the release tag and GitHub Release.
4. Only after every selected deployment has succeeded, it advances the committed
   development version and pushes that update.

When no release version is supplied, the workflow removes a trailing
`-SNAPSHOT` from the committed version. The version is then released normally,
and the next development version is committed only after success. A supplied
release version is temporary: it is used only for the artifacts and Git tag,
without changing or advancing source versions.

The release tag also protects the source tree. Automatic releases tag the
tested release source. Manual version overrides tag the original source tree,
so a temporary version never becomes a committed source change. Before the
final development-version update, the workflow checks that the release branch
has not moved. If it moved or a later deployment failed, published artifacts
and tags are not removed or rewritten; a maintainer must review and reconcile
the remaining state manually.

**Every new automated deployment must follow these rules:**

- Validate and build it before publication.
- Publish it only after the complete release has been authorized and all
  required earlier gates pass.
- Treat release versions and package versions as immutable.
- Advance source or package development versions only after the deployment
  succeeds.
- Check that the release branch still points to the original release commit
  before committing development-version changes.
- Fail safely instead of rewriting published artifacts, tags, or source history.

#### Git tagging strategy

For an automatic release, the tag (`v<release-version>`) points to the release
source, including the release POM version. For a manual version override, it
points to the original source tree: the overridden POM version exists only in
the published artifacts, not in Git. The tag is created before the next
development commit.

#### Auto-generated release notes

When the GitHub Release is created, the workflow calls GitHub's
[Generate release notes API](https://docs.github.com/en/rest/releases/releases#generate-release-notes-content-for-a-release)
to populate the release body automatically from merged pull requests since the
previous release tag. No manual editing of release notes is required.

Pull requests are grouped into labelled sections (New Features, Bug Fixes,
etc.) as defined in `.github/release.yml`. To get a PR into the right section,
apply the appropriate label before merging it. An **Artifacts** footer links
to Maven Central and/or Docker Hub only when those destinations were selected.

### Version Scheme

Leave the version input blank to release the committed version (removing a
trailing `-SNAPSHOT` if present). The next development version is committed
only after the GitHub release and every selected publication succeed. Supplying
any manual version, stable or pre-release, never commits that version or bumps
development versions. Dry runs never push changes.

| Branch | Current (SNAPSHOT) | `release_version` input | Released as | Next dev |
|---|---|---|---|---|
| `main` | `1.0.0-SNAPSHOT` | _(none)_ | `1.0.0` | `1.1.0-SNAPSHOT` ¹ |
| `main` | `1.1.0-SNAPSHOT` | _(none)_ | `1.1.0` | `1.2.0-SNAPSHOT` ¹ |
| `main` | `1.1.1-SNAPSHOT` | _(none)_ | `1.1.1` | `1.1.2-SNAPSHOT` |
| `main` | `1.2.0` | _(none)_ | `1.2.0` | `1.3.0-SNAPSHOT` |
| `main` | `1.2.0-M2` | _(none)_ | `1.2.0-M2` | `1.3.0-SNAPSHOT` |
| `main` | `1.2.0-SNAPSHOT` | `2.0.0` | `2.0.0` | _(unchanged)_ |
| `lts/1.0` | `1.0.1-SNAPSHOT` | _(none)_ | `1.0.1` ³ | `1.0.2-SNAPSHOT` |
| `lts/1.0` | `1.0.8-SNAPSHOT` | _(none)_ | `1.0.8` ³ | `1.0.9-SNAPSHOT` |
| `main` | `1.0.0-SNAPSHOT` | `1.0.0-RC1` | `1.0.0-RC1` ² | _(unchanged)_ |
| `main` | `1.0.0-SNAPSHOT` | `1.0.0-RC2` | `1.0.0-RC2` ² | _(unchanged)_ |
| `main` | `1.0.0-SNAPSHOT` | `1.0.0-SNAPSHOT1` | `1.0.0-SNAPSHOT1` ² | _(unchanged)_ |
| `lts/1.0` | `1.0.1-SNAPSHOT` | `1.0.1-RC1` | `1.0.1-RC1` ² | _(unchanged)_ |

> ¹ On `main`, after any `X.Y.0` release the next dev version advances to `X.(Y+1).0-SNAPSHOT`
> because new backwards-compatible features belong in the next minor version.
> The `lts/X.Y` branch owns `X.Y.z` patch maintenance.
>
> ² Qualified releases are published as pre-releases and do not move Docker
> `latest`. Manual overrides leave the committed version unchanged.
>
> ³ **LTS releases** (from an `lts/X.Y` branch): the Docker image is **not** tagged as `latest`
> and the GitHub Release is **not** marked as "Latest". Both markers track the newest line
> released from `main`, so an LTS maintenance release must never move them backwards.

See [`documents/VERSIONING.md`](../VERSIONING.md) for full version attribution rules
and [`documents/guides/LTS_BRANCHING.md`](guides/LTS_BRANCHING.md) for LTS branch creation.

The version update is performed by Maven Versions Plugin:

```bash
mvn versions:set -DnewVersion=<version> -DprocessAllModules=true -DgenerateBackupPoms=false
```

This updates:
- Every module's `<version>` tag
- Every module's `<parent><version>` tag
- Every inter-module dependency `<version>` tag whose value matched the old version

If publication succeeds but a later selected release or the final branch push
fails, published artifacts and tags remain, but the development version is not
bumped. Resolve the failure, then advance the relevant versions manually after
verifying every requested publication; immutable artifacts may prevent rerunning
the full release unchanged.

### Dry Run Mode

Checking **Dry run** will:
- Calculate and print both versions (release + next dev)
- Set the release version in pom files and compile all modules (but not install/deploy)
- **Skip** Maven Central deployment
- **Skip** Docker Hub push
- **Skip** git commits and push

Useful for verifying the version logic without publishing anything.

---

## Manual Release Process

Use this process only when the automated workflow is unavailable.

> **Before starting:**
> - Make sure you are on `main` and it is up to date.
> - Confirm that all CI tests pass on the latest commit.

### Step 1 — Update versions

```bash
# Replace 0.4.1-SNAPSHOT with the desired release version (e.g. 0.4.2-beta)
mvn versions:set -DnewVersion=0.4.2-beta -DprocessAllModules=true -DgenerateBackupPoms=false
```

Verify that all `pom.xml` files (root + modules) now show `0.4.2-beta`.

### Step 2 — Enable release plugins

In `pom.xml` (root) and `ojp-jdbc-driver/pom.xml`:
uncomment the `maven-gpg-plugin` and `central-publishing-maven-plugin` blocks.

> **Note:** When using the automated workflow you do **not** do this step —
> the `release` Maven profile (activated by `-Prelease`) handles it automatically.

### Step 3 — Deploy parent POM

```bash
mvn deploy -N -DskipTests
```

Go to <https://central.sonatype.com/publishing/deployments> and **publish** the
staged parent POM. Wait until it shows **Published** before continuing.

### Step 4 — Install local dependencies

```bash
mvn clean install -pl ojp-grpc-commons -DskipTests
mvn clean install -pl ojp-testcontainers -DskipTests
```

These modules are needed in the local repository before deploying modules that
depend on them.

### Step 5 — Deploy all library modules

```bash
mvn clean deploy -pl ojp-jdbc-driver     -DskipTests
mvn clean deploy -pl ojp-testcontainers  -DskipTests
mvn clean deploy -pl spring-boot-starter-ojp -DskipTests
mvn clean deploy -pl ojp-datasource-api  -DskipTests
mvn clean deploy -pl ojp-datasource-dbcp -DskipTests
mvn clean deploy -pl ojp-datasource-hikari -DskipTests
mvn clean deploy -pl ojp-xa-pool-commons -DskipTests
```

Publish each staged bundle on <https://central.sonatype.com/publishing/deployments>.

### Step 6 — Build and push Docker image

```bash
# Download open-source JDBC drivers first
bash ojp-server/download-drivers.sh ./ojp-server/ojp-libs

# Build locally first to verify
docker build -t rrobetti/ojp:<version> ojp-server/

# Push to Docker Hub
docker login
docker push rrobetti/ojp:<version>
docker tag rrobetti/ojp:<version> rrobetti/ojp:latest
docker push rrobetti/ojp:latest
```

Verify at <https://hub.docker.com/r/rrobetti/ojp>.

### Step 7 — Commit, tag, and push

```bash
git add -A
git commit -m "chore(release): prepare release 0.4.2-beta"
git tag -a v0.4.2-beta -m "Release 0.4.2-beta"
```

### Step 8 — Re-comment the release plugins

Uncomment → comment the `maven-gpg-plugin` and `central-publishing-maven-plugin`
blocks back in both pom files.

### Step 9 — Bump to next development version

```bash
mvn versions:set -DnewVersion=0.4.2-SNAPSHOT -DprocessAllModules=true -DgenerateBackupPoms=false
git add -A
git commit -m "chore(release): prepare next development iteration 0.4.2-SNAPSHOT"
git push origin main
git push origin v0.4.2-beta
```

### Step 10 — Create GitHub Release

Go to **GitHub → Releases → Draft a new release**, select the tag `v0.4.2-beta`,
and click **Generate release notes** to auto-populate the body from merged PRs
since the previous release. Review and publish.

---

## Maven Central Integration Guide

### Namespace Registration

Artifacts are published under the Maven **groupId** `org.openjproxy`.
Sonatype Central requires the namespace to be verified before any artifacts can
be published. Verification is done once per namespace (see [Prerequisites](#1-sonatype-central-account)).

### Credentials

Sonatype Central uses **User Tokens** for authentication, not your login
credentials. Tokens are generated per account on the Sonatype Central portal:

- URL: <https://central.sonatype.com/account>
- Token format: the username looks like a UUID, the password is a long random string.

These are stored as `SONATYPE_USERNAME` and `SONATYPE_PASSWORD` in GitHub Secrets,
and injected into Maven's `settings.xml` by `actions/setup-java@v4`:

```yaml
- uses: actions/setup-java@v4
  with:
    server-id: central           # matches <publishingServerId>central</publishingServerId>
    server-username: SONATYPE_USERNAME
    server-password: SONATYPE_PASSWORD
```

At runtime the plugin reads `SONATYPE_USERNAME` and `SONATYPE_PASSWORD` environment
variables mapped to that server entry.

### Required Artifacts

Maven Central enforces the presence of **four files** per artifact:

| File | Generated by |
|------|-------------|
| `*.jar` | Normal Maven build |
| `*-sources.jar` | `maven-source-plugin` (in `release` profile) |
| `*-javadoc.jar` | `maven-javadoc-plugin` (in `release` profile) |
| `*.jar.asc` etc. | `maven-gpg-plugin` (in `release` profile) |

### The Release Profile

The parent `pom.xml` declares a Maven profile `release` (activated by `-Prelease`)
that enables all three publishing requirements:

```xml
<profile>
  <id>release</id>
  <build>
    <plugins>
      <!-- 1. Sources JAR -->
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-source-plugin</artifactId>
        ...
      </plugin>
      <!-- 2. Javadoc JAR -->
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-javadoc-plugin</artifactId>
        ...
      </plugin>
      <!-- 3. GPG signing (loopback mode for CI) -->
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-gpg-plugin</artifactId>
        ...
      </plugin>
      <!-- 4. Sonatype Central publishing -->
      <plugin>
        <groupId>org.sonatype.central</groupId>
        <artifactId>central-publishing-maven-plugin</artifactId>
        <version>1.0.0-RC1</version>
        <extensions>true</extensions>
        <configuration>
          <publishingServerId>central</publishingServerId>
          <autoPublish>true</autoPublish>
          <waitForPublishing>true</waitForPublishing>
        </configuration>
      </plugin>
    </plugins>
  </build>
</profile>
```

**Key configuration options:**

| Option | Value | Meaning |
|--------|-------|---------|
| `autoPublish` | `true` | Publish automatically after validation (no manual portal step) |
| `waitForPublishing` | `true` | Block the build until publishing completes (required for CI success) |
| `publishingServerId` | `central` | Must match the `<server><id>` in Maven settings |

### ojp-server: Distribution

`ojp-server` is distributed in two forms:

- **Executable JAR → Maven Central** — produced by `maven-shade-plugin` as the main
  artifact. This is a self-contained, runnable JAR that includes all
  dependencies and sets `org.openjproxy.grpc.server.GrpcServer` as the main class. Users
  can download and run it without Docker:
  ```bash
  java -jar ojp-server-<version>.jar
  ```
- **Docker image → Docker Hub** — built via a multi-stage `Dockerfile` (jlink custom JRE on Alpine, ~127MB). Open-source JDBC drivers are downloaded into `ojp-libs/` before the build and copied into the image.

  The image does not declare `EXPOSE` — port mapping is the operator's responsibility via `-p`. The server defaults to port `1059` (gRPC) and `9159` (Prometheus) as defined in `ServerConfiguration`; override at runtime with `-e OJP_SERVER_PORT=<port>` and `-e OJP_PROMETHEUS_PORT=<port>`, with a matching `-p` on the `docker run` command.

Either or both can be published in the same release workflow run when selected.

---

## Post-Release Checklist

After the workflow completes:

- [ ] If selected, confirm Maven Central publication: <https://central.sonatype.com/search?q=org.openjproxy>
- [ ] If selected, verify the Docker image: `docker pull rrobetti/ojp:<version>`
- [ ] Check the GitHub Release page for the new tag and release notes
- [ ] Verify `main` branch now shows the next `SNAPSHOT` version
- [ ] Update the website / documentation to reference the new version
- [ ] Announce the release (GitHub Discussions, Discord, etc.)

---

## Troubleshooting

### "GPG signing failed"

- Ensure `GPG_PRIVATE_KEY` contains the full ASCII-armored key including the
  `-----BEGIN PGP PRIVATE KEY BLOCK-----` and `-----END PGP PRIVATE KEY BLOCK-----` lines.
- Ensure `GPG_PASSPHRASE` matches the passphrase used when the key was created.
- The public key must be uploaded to a keyserver (e.g. `keyserver.ubuntu.com`).

### "401 Unauthorized from Sonatype"

- The credentials must be **User Tokens**, not your login username/password.
- Regenerate the token at <https://central.sonatype.com/account> and update the secrets.

### "Namespace not verified"

- The `org.openjproxy` namespace must be verified before any artifacts can be published.
- Follow the verification steps in [Prerequisites](#1-sonatype-central-account).

### "Push to main failed — branch protection"

- The workflow uses `RELEASE_TOKEN` (a PAT) to push commits and tags.
- If `RELEASE_TOKEN` is not set, it falls back to `GITHUB_TOKEN`, which may not
  have permission to push to protected branches.
- See [Branch Protection](#5-branch-protection) for solutions.

### "Git push preflight failed" or a release tag push is rejected

- Branch write access does not imply tag write access. Check tag rulesets and
  ensure the `RELEASE_TOKEN` owner can create `v*` tags and delete the temporary
  preflight tag.
- If cleanup fails, remove the temporary tag named in the error before retrying.
- A generic remote rejection such as `(failed)` does not identify the underlying
  server-side reason. Check repository settings and GitHub service status rather
  than assuming a token scope or ruleset error.
- If a release fails after publishing, inspect Maven Central, Docker Hub, and
  remote Git refs before retrying; published Maven versions cannot be overwritten.

### "versions:set did not update inter-module dependency versions"

- Run `mvn versions:set` with `-DprocessAllModules=true` (already the default in
  the workflow).
- If a dependency version still shows the old value, manually update that `pom.xml`
  and commit the fix.

### "Deployment fails intermittently"

This is a known occasional issue (noted in the original manual process) with Sonatype
Central. Re-running the workflow (or re-running from the failed step) typically resolves it.

### Docker build fails: "proprietary JDBC drivers in pom.xml"

Ensure `ojp-server/pom.xml` does not contain proprietary JDBC driver dependencies
(e.g. Oracle, IBM DB2 commercial) before the Docker image build step. These must
not be baked into the public Docker image.

---

## Suggestions for Future Improvements

### 1. ~~Remove the `-beta` suffix after `1.0.0-GA`~~ ✅ Implemented

The release workflow now produces plain `X.Y.Z` versions (no suffix) for all GA releases
from `1.0.0` onwards. The `-beta` path has been removed.

### 2. Semantic versioning automation

Consider using [Conventional Commits](https://www.conventionalcommits.org/) and
a tool like [semantic-release](https://semantic-release.gitbook.io/) or
[release-please](https://github.com/googleapis/release-please) to automate version
bumps based on commit messages (patch for `fix:`, minor for `feat:`, major for
`BREAKING CHANGE:`).

### 3. Separate release branch strategy

Instead of pushing directly to `main`, open a release PR:

```yaml
# In the workflow: push to a release branch and open a PR
git checkout -b "release/v${{ steps.versions.outputs.release }}"
git push origin "release/v${{ steps.versions.outputs.release }}"
gh pr create --base main --title "chore(release): v${{ steps.versions.outputs.release }}" --body "..."
```

This preserves the review gate even during releases and leaves a clear audit trail.

### 4. Staging mode for manual approval

If you want a final human review before publishing to Maven Central, change
`autoPublish` to `false` in the release profile:

```xml
<autoPublish>false</autoPublish>
```

The workflow will stage the artifacts and you manually approve them at
<https://central.sonatype.com/publishing/deployments>.

### 5. Publish ojp-grpc-commons separately

`ojp-grpc-commons` has no source/javadoc plugins in its own `pom.xml`. These are
now provided by the parent's `release` profile, but adding them explicitly to the
module's `pom.xml` (for documentation clarity) would make each module self-contained.

### 6. Rollback workflow

Add a companion `rollback.yml` workflow that, given a version tag, reverts the
pom changes and allows re-release from the same version. Useful if Maven Central
publication succeeds but Docker push fails.

### 7. ~~Changelog automation~~ ✅ Implemented

GitHub automatic release notes are now enabled via `generate_release_notes`
in the release workflow and configured through `.github/release.yml`. Pull
request labels control which section each PR appears in. No third-party tools
are needed.

### 8. Reusable workflow

Extract the version calculation and Maven deploy steps into a
[reusable workflow](https://docs.github.com/en/actions/using-workflows/reusing-workflows)
so that sub-projects or forks can invoke the same release logic without duplicating YAML.
