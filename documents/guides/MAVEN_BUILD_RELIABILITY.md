# Maven build reliability report

The verification workflow, offline JDBC artifact handoff, and CI selection regressions are based on upstream `main` at `c1cf9233a8f817e12614bc16ce60b31982042f35`. Local validation covers workflow syntax and the verification utilities. Hosted acceptance remains unverified. This report has no hosted run ID, build durations, or first-attempt success rates to report.

## Reactor review

| Reactor component | Build contract checked |
| --- | --- |
| `ojp-parent` | Root aggregation, shared dependency and plugin configuration, Checkstyle, and Maven Wrapper 3.9.16. The default reactor packages all nine Java modules together on JDK 25. |
| `ojp-grpc-commons` | Protobuf and gRPC generation from `ojp-grpc-contract/proto`, including the regenerated `StatementServiceGrpc` class. The contract directory has no Maven module of its own. |
| `ojp-jdbc-driver` and `ojp-testcontainers` | Java 11 class files. The JDBC reactor also includes gRPC commons and is built on JDK 11, 17, 21, and 25. Verify primary JARs, the JDBC service descriptor, and the archive of installed reactor dependencies and compiled test classes. |
| `ojp-datasource-api`, `ojp-datasource-hikari`, `ojp-datasource-dbcp`, and `ojp-xa-pool-commons` | Java 11 class files and primary JARs in the full reactor. |
| `spring-boot-starter-ojp` | Java 17 class files and primary JAR, including a separate build using JDK 17. |
| `ojp-server` | Java 25 class files, shaded executable JAR, runtime service descriptors, and startup with `java -jar`. |
| `scripts/odbc-jdbc-drivers` and `ojp-odbc-integration` | Profile-only POM modules. Exercise `odbc-driver-versioning` and `odbc-integration-tests`, provision every supported driver through Maven, and check the driver JARs and their JDBC service descriptors. Stop the ODBC lifecycle at driver provisioning before native test execution. |

## Active workflow review

| Workflow | Maven and suite-selection findings |
| --- | --- |
| `main.yml` | Selected reactor verification, shared server images, per-JDK JDBC build artifacts with an offline Maven repository, and H2-first integration gating. Final status requires every selected job to succeed and every expected dependency to be represented in the final result. The explicit H2 XA invocation requires a fresh Surefire report with executed tests. |
| `ci-test-selection.yml` | Reusable merge-base selector for Main, Dart, Go, PHP, and Node. Maven descriptors, wrapper and shared build changes trigger full selection. Missing diff evidence also triggers full selection. |
| `cpp-odbc-database-integration.yml` | Reusable native/database suite invoked by Main. Uses the profile-driven Maven ODBC harness and retains its existing database matrix. |
| `dart-h2-l1.yml`, `go-h2.yml`, `php-pdo-crud-test.yml` | Each prepares a Java server and has a final result check that rejects a skipped selected job. |
| `node-client-integration.yml` | H2 gates the selected database jobs. Node and TypeORM keep their existing matrices. The final result requires all jobs implied by selection. Jest report checks require a passing test in each selected database invocation. |
| `node-oracle-integration.yml`, `node-db2-integration.yml`, `node-cockroachdb-integration.yml` | Reusable Node database jobs with their own server and JDBC provisioning. Results are required by the Node caller when selected. |
| `docker-build.yml` | Manually builds the server reactor and prepares server images. |
| `refresh-ci-base-images.yml` | Refreshes Docker base-image mirrors used by CI. |
| `meterian-scanner.yml` | Independent security scan. |
| `release.yml`, `release-odbc.yml`, `odbc-release-build.yml` | Maven Central and Docker release orchestration, ODBC release authorization, and native archives. Signing, publishing, native release builds, Docker image deployment, and the server's `run-ojp-server` and `docker-build` profiles remain governed by their existing workflows. |

## Hosted acceptance

Dispatch **Maven build reliability** from the repository's Actions tab once the workflow is on the default branch. The run uses the selected ref's exact commit SHA for every checkout. The checkout starts with no modified, untracked, or ignored inputs. Each experiment uses the checked-in Maven wrapper, Temurin, Ubuntu 24.04, UTC, explicit Maven settings, and a private Maven repository. Cold and warm results must agree on Java and Maven versions and runner OS and architecture. The runner image revision is recorded to help investigate image changes. [GitHub's workflow dispatch requirements](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#workflow_dispatch)

- Six **cold** builds start in separate fresh checkouts with empty local repositories and resolve from Maven Central.
- Six **warm** builds use separate fresh checkouts and run Maven offline. A dedicated hosted seed job resolves third-party dependencies and Surefire's runtime provider on the same SHA. It strips all local `org.openjproxy*` content before upload and transfers only the Maven repository. Every warm build checks that the repository is populated and contains no OJP artifacts before building.
- Four **JDBC consumers** restore only the corresponding cold producer's archive through Main CI's restore action. The archive carries compiled classes and a private Maven repository with the installed OJP artifacts, Surefire and its JUnit provider, and test dependencies. Each consumer uses the hosted runner's Maven, as Main CI does, and invokes `surefire:test` directly and offline. A fresh `DriverConnectUrlTest` report must show execution. The consumer starts with a clean checkout and no dependency-cache restore. It performs no compilation and cannot fall back to Central.
- The **report** requires the dependency seed, all twelve builds, and all four consumers to succeed on workflow attempt 1. Every cold/warm pair must have matching primary and attached JAR inventories, JAR entry names, compiled class versions and counts, and, for the full reactor, provisioned driver filenames. The comparison ignores ZIP timestamps, entry ordering, and manifest values. It does not compare whole-file bytes or claim a reproducible signed release.

Each matrix disables fail-fast and caps parallelism at four. The job timeouts cap one dispatch at 318 hosted runner-minutes, including seeding, artifact transfer, and reporting. There are no automatic build retries. The existing integration workflows remain the acceptance checks for database behavior. This verification deliberately uses `-DskipTests` for compilation and packaging and executes the named JDBC smoke test in the consumer. Existing database coverage remains in its normal workflows.

The run summary and downloadable report list each expected experiment, first-attempt result, elapsed seconds, failure category, and runner image. Individual artifacts contain phase commands, exit codes, logs, toolchain metadata, package inventories, and available Surefire XML. Evidence is retained for 14 days. Dependency and build transfer archives expire after two days. A runner loss, cancellation, or artifact upload failure may leave only Actions job logs. The report treats missing evidence as a failed acceptance condition.

## PR #25 investigation

On the first Main CI attempt, PostgreSQL on JDK 17 and 21, Oracle on JDK 21, and DB2 on JDK 11 reached `surefire:test` and failed to fetch the Surefire 3.2.5 POM. Maven Central returned HTTP 429 before the test provider could start. Java reactor verification, JDBC artifact production, and the H2 matrix passed in that run. [Original Main CI run](https://github.com/felipestanzani/ojp/actions/runs/50821364487)

The JDBC producer now runs the existing `DriverConnectUrlTest` once per JDK before publication, which resolves Surefire's runtime provider. Main CI integration jobs restore the producer archive for the same commit and run Maven offline. The handoff retains Maven repository IDs for provenance and excludes settings credentials, partial transfers, and producer test reports. Hosted acceptance for this change requires the original four failing jobs to reach actual test execution on the new commit, with the existing H2 gate and database coverage intact. If an offline input is missing, the consumer fails and exposes the missing Maven coordinate.

## Shared server inputs for Python CI

On the next Main CI attempt, the shared JDBC producers, all eight H2 jobs, PostgreSQL on JDK 17 and 21, and DB2 on JDK 11 passed. Oracle was cancelled during test execution. The Python/MySQL job still compiled its own server and failed in the root project before compilation because Maven Central returned HTTP 429 for `maven-clean-plugin:3.2.0`. [Main CI attempt after the offline JDBC change](https://github.com/felipestanzani/ojp/actions/runs/50856403312)

The Python H2, PostgreSQL and six database matrix jobs now download the same run's server JAR and JDBC drivers. Python-only changes still select those producers. The server JAR producer resolves and packages the reactor once for both Python and the Java image job. One driver producer resolves the existing Maven driver profiles and uses a versioned driver cache. Python jobs stage the four common drivers and add only the vendor driver selected by their existing matrix where applicable. The image job stages all seven. The Python launch commands, selected tests and database matrix stay as before. The producer logs are archived on build or provisioning failure.

## JDBC producer dependency cache

Main CI uses a dedicated GitHub Actions cache for each JDBC producer's Maven repository. The cache is keyed by runner OS and architecture, target JDK, repository mode (Central or the trusted Central mirror), and the digest of the Maven POMs and wrapper inputs. When a POM changes, a restore prefix lets the producer reuse downloads from the latest accessible cache for the same environment. Maven resolves the current POM and fetches any missing coordinates. A successful job saves the resulting dependencies under the new key. GitHub limits which cache entries a workflow can access across branches and PRs. [GitHub Actions cache matching and access rules](https://docs.github.com/en/actions/reference/workflows-and-actions/dependency-caching#cache-key-matching)

The producer removes locally installed OJP artifacts after cache restore and before cache save. It also removes partial downloads and transfer-failure markers before save. The cache path contains only the Maven repository and excludes Maven settings and credentials. Consumers keep using the same-run, same-commit archive offline. The manual reliability workflow keeps its independent cold and warm scenarios and does not use this persistent cache. A cold or expired cache or a new coordinate can still require Maven Central access.

## Failure investigation

1. Keep the original run URL and save its report, experiment artifacts, and job logs before retention expires. Record the SHA, run attempt, scenario, JDK, Maven version, runner image, failed phase, and observed failure category.
2. Start with the recorded command, exit code, and phase log. Compare the independent cold and warm outcomes for the same scope. Check Maven resolution and checksum errors, generated sources and class versions, package inventories, and Surefire XML as applicable. Treat the failure category as a triage hint.
3. If more evidence is needed, define a separate hosted experiment with a stated hypothesis and changed input or diagnostic, such as checking one dependency coordinate against Central, inspecting one archive, or adding instrumentation in a follow-up commit. Preserve its run URL alongside the original. Do not use **Re-run jobs** to turn the same run green. A subsequent passing experiment does not supersede the original failure.
4. Record the explanation or remaining uncertainty in the incident notes. After a fix, use a new first-attempt dispatch of the fixed commit and link both runs.

## Validation and open issues

- **Static validation passed.** All 17 workflow files passed actionlint 1.7.12. Selector tests cover root, module and profile POMs, wrapper inputs, the shared contract, CI scripts, scoped client changes, documentation, rename handling, and unavailable diff evidence. All 29 Maven mirror unit tests passed. Local fixtures also exercised the archive layout, private offline restore, missing Surefire input, mirror credential exclusion, commit matching, report verdicts, and rejection of an all-skipped Surefire report.
- **Hosted acceptance is pending.** The workflow is new and must reach the repository's default branch for manual dispatch. The local implementation and review did not include a hosted dispatch. Offline compatibility, actual driver provisioning and artifact consumption, timings, and first-attempt success remain unmeasured.
- **Scope of the verdict.** Verification isolates its own repository and settings. The normal CI Maven mirror, GitHub dependency cache, container image paths, and signed release paths retain their separate acceptance checks. A single dispatch measures these conditions for one commit and one hosted runner family.
