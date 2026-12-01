# Docker Image Variants: Architecture Analysis

## Problem and current architecture

The server Dockerfile links a Java 25 runtime using `jdeps` on the executable
server JAR followed by `jlink`. JDBC drivers and providers can also be loaded
from `ojp-libs` by a context class loader and discovered with `ServiceLoader`.
Those external JARs are not inputs to `jdeps`, and reflective dependencies are
not reliably visible to static analysis. A provider can therefore require a
JDK module absent from the image. Existing image tags must keep working.

## Decision

Keep the current jdeps/jlink command for **Slim**, the optimized default.
Provide **Full**, the extensible distribution, from the same Temurin 25 Alpine
JDK and same shared server/runtime stage. Both use the same JAR, libraries,
user, paths, flags and entrypoint. Full copies the JDK, not a vendor JRE:
the Temurin Alpine image tested has no `jmods`; `jlink --add-modules
ALL-MODULE-PATH` cannot find archives and linking the explicit complete module
list fails for `jdk.jlink`. A subset or vendor JRE could silently omit modules.
Full includes development tools and has a larger update and security surface.
The images still require compatible third-party and native dependencies.

```mermaid
flowchart LR
  jar[One server JAR] --> deps[jdeps and jlink]
  jdk[Temurin 25 Alpine JDK] --> deps
  jdk --> full[Full JDK]
  jar --> common[Shared Alpine application layer]
  common --> slim[Slim target]
  deps --> slim
  common --> fulltarget[Full target]
  full --> fulltarget
  libs[External JAR directory] --> common
```

```mermaid
flowchart LR
  build[Build release JAR once] --> images[Build Slim and Full]
  images --> validate[Startup, module inventory, artifact hash and SPI checks]
  validate -->|both pass| publish[Maven and Docker Hub publication]
  validate -->|either fails| stop[Stop release]
  publish --> versioned[Version, version-slim, version-full]
  publish -->|non-LTS GA only| aliases[latest, slim, full]
```

The release and manually dispatched Docker Hub workflows publish native
runner-architecture images, as before; no additional platforms are claimed.
The PR workflow uses Buildx caching and runs the existing H2 JDBC suite against
both variants. Other database-specific jobs retain their existing Slim coverage.
Release validation compares Full's module list with the source JDK, verifies
the JAR hash and discovers a test-only provider requiring `jdk.jshell`. The
test provider is compiled outside the production image build and mounted
externally. Service-loaded and reflective dependencies may still fail later at
runtime; the diagnostic preserves the exception and distinguishes likely JDK
classes from missing third-party classes without scanning the classpath.

## Alternatives and trade-offs

* A single large image preserves compatibility but removes the existing size optimization.
* Adding every known external module to Slim is incomplete for future plugins
  and increases the default footprint.
* A JRE or partial linked runtime avoids tools but does not guarantee all
  distribution modules. The all-module linking experiment above failed.
* Per-provider images can be smaller but require customers to maintain and
  retest their own module list and handle dynamic dependencies.

Full includes more tools and modules to patch and scan. Neither image runs as
root. Use trusted providers and JARs: they execute with the server's
permissions. Update both images together when Java or Alpine security fixes
are released. Existing unqualified tags and the default Docker target remain
Slim. Pre-release and LTS builds do not move stable aliases. Tag publication
itself is not atomic; registry failure after the validation gate can leave
some tags updated and needs a retry.

## Measurements

For reproducible comparison, build the previous Dockerfile and both targets
with the same JAR, library directory and base image. The validation script
prints `java --list-modules`, counts, `/opt/java` disk usage, image inspect
size, gzip-compressed and uncompressed exported root filesystem tar sizes, and
startup time. Export tar sizes are not registry wire sizes; registry layer
compression and sharing vary. Startup is a single wall-clock sample through
the readiness log and socket, not a benchmark. JVM memory and query latency
cannot be inferred from image size.

One x86-64 local sample using Temurin 25.0.5.1, Alpine 3.21, the same
1.2.0-SNAPSHOT JAR and four downloaded JDBC drivers:

| Image | Rootfs tar | Gzip rootfs tar | `/opt/java` | Modules | Startup |
|---|---:|---:|---:|---:|---:|
| Previous Dockerfile | 132,128,256 B | 97,135,260 B | 63,552 KiB | 17 | 2.88 s |
| Slim | 132,128,256 B | 97,135,196 B | 63,552 KiB | 17 | 2.92 s |
| Full | 328,681,472 B | 147,660,428 B | 255,696 KiB | 69 | 2.88 s |

These are measurements of one build, not release size or performance
guarantees. Slim's module inventory was `java.base`, `java.datatransfer`,
`java.desktop`, `java.logging`, `java.management`, `java.naming`,
`java.prefs`, `java.rmi`, `java.scripting`, `java.security.jgss`,
`java.security.sasl`, `java.sql`, `java.transaction.xa`, `java.xml`,
`jdk.httpserver`, `jdk.jfr`, and `jdk.unsupported`. Full contained:

```text
java.base java.compiler java.datatransfer java.desktop java.instrument
java.logging java.management java.management.rmi java.naming java.net.http
java.prefs java.rmi java.scripting java.se java.security.jgss java.security.sasl
java.smartcardio java.sql java.sql.rowset java.transaction.xa java.xml java.xml.crypto
jdk.accessibility jdk.attach jdk.charsets jdk.compiler jdk.crypto.cryptoki
jdk.crypto.ec jdk.dynalink jdk.editpad jdk.graal.compiler
jdk.graal.compiler.management jdk.hotspot.agent jdk.httpserver jdk.incubator.vector
jdk.internal.ed jdk.internal.jvmstat jdk.internal.le jdk.internal.md jdk.internal.opt
jdk.internal.vm.ci jdk.jartool jdk.javadoc jdk.jcmd jdk.jconsole jdk.jdeps
jdk.jdi jdk.jdwp.agent jdk.jfr jdk.jlink jdk.jpackage jdk.jshell jdk.jsobject
jdk.jstatd jdk.localedata jdk.management jdk.management.agent jdk.management.jfr
jdk.naming.dns jdk.naming.rmi jdk.net jdk.nio.mapmode jdk.sctp jdk.security.auth
jdk.security.jgss jdk.unsupported jdk.unsupported.desktop jdk.xml.dom jdk.zipfs
```

The matching JDK's `java --list-modules` is the authoritative inventory;
the validation log records all names and versions on each build. Idle memory
was not measured.

## Helm proposal (separate repository)

`Open-J-Proxy/ojp-helm` currently uses `image.repository`, `image.tag` and
`.Chart.AppVersion`, with the StatefulSet rendering
`image.tag | default .Chart.AppVersion`. Keep that convention: add
`image.variant: slim` with allowed values `slim` and `full`. When `image.tag`
is nonempty, use it verbatim regardless of variant. Otherwise use
`.Chart.AppVersion` for Slim and append `-full` for Full. This preserves
existing explicit tags and defaults without adding a redundant `image.version`.
Add Helm rendering tests for default, Full, pre-release versions, and explicit
tags (including tags already ending in `-full`). Chart releases must use an
appVersion that actually publishes the selected variant.

## Acceptance and residual risk

Validate both startup paths, external JAR loading, Full module completeness,
identical application artifacts, built-in drivers and H2 behavior, plus the
negative/positive provider probe before publication. Run database-specific
and provider integration suites against both where infrastructure permits.
There is no general preflight for reflective, dynamic or native dependencies;
users must test their actual providers. Architecture-specific builds, registry
layer sizes, idle memory, and real database workloads should be measured in
their deployment environment.
