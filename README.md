<img referrerpolicy="no-referrer-when-downgrade" src="https://static.scarf.sh/a.png?x-pxid=d0bcc022-901a-411e-a8de-ac19a21576dd" />

# Open J Proxy

![Release](https://img.shields.io/github/v/release/Open-J-Proxy/ojp?include_prereleases)
[![Main CI](https://github.com/Open-J-Proxy/ojp/actions/workflows/main.yml/badge.svg)](https://github.com/Open-J-Proxy/ojp/actions/workflows/main.yml)
[![Spring Boot/Micronaut/Quarkus Integration](https://github.com/Open-J-Proxy/ojp-framework-integration/actions/workflows/main.yml/badge.svg)](https://github.com/Open-J-Proxy/ojp-framework-integration/actions/workflows/main.yml)
[![License](https://img.shields.io/github/license/Open-J-Proxy/ojp.svg)](https://raw.githubusercontent.com/Open-J-Proxy/ojp/master/LICENSE)

[![security status](https://www.meterian.com/badge/gh/Open-J-Proxy/ojp/security?branch=main)](https://www.meterian.com/report/gh/Open-J-Proxy/ojp)
[![stability status](https://www.meterian.com/badge/gh/Open-J-Proxy/ojp/stability?branch=main)](https://www.meterian.com/report/gh/Open-J-Proxy/ojp)

---

<a id="📘-free-open-j-proxy-ebook"></a>
## 📘 Free Open J Proxy eBook

Learn how Open J Proxy works, how to deploy it, and how to use it in production.

**[Download the free Open J Proxy eBook →](https://openjproxy.com/register-to-ojp-email-list.html)**

---

**Community:** [Website](https://openjproxy.com) · [LinkedIn](https://www.linkedin.com/company/open-j-proxy) · [Discord](https://discord.gg/J5DdHpaUzu)

---

**An open-source, intelligent database proxy and connectivity control plane that centralizes connection management, optimizes database resource utilization, and provides workload isolation, intelligent routing, and high availability** — delivered through JDBC and other language-native clients, with a Layer 7 proxy server. OJP sits between your applications and your relational databases and provides backpressure, rich observability, client-side reactive throttling, slow-vs-fast query segregation, and load balancing / failover.

<a id="overview"></a>
## System picture

This component map shows who communicates with whom, **not the sequence of a query**. The server owns the real database connections; the OJP client is part of the application.

```mermaid
flowchart LR
    app["Application<br/>using OJP client*"] <-->|"gRPC requests and responses"| server["OJP server"]
    server <-->|"Server-managed JDBC connections"| db["Database"]
```

\* JDBC is OJP's standard client implementation. Other implementations are available at different support levels: [C++ ODBC](ojp-client-cpp-odbc/README.md), [Dart Drift](ojp-client-dart-drift/README.md), [.NET ADO.NET](ojp-client-dotnet-ado-net/README.md), [Go `database/sql`](ojp-client-go-database-sql/README.md), [Node.js driver](ojp-node-driver/README.md) with its [TypeORM adapter](ojp-node-typeorm-adapter/README.md), [PHP PDO](ojp-client-php-pdo/README.md), [Python DB-API](ojp-client-python-dbapi/README.rst), and [Ruby DBI](ojp-client-ruby-dbi/README.md). See [client implementation levels](documents/multi-language-client-spec/CLIENT_IMPLEMENTATION_LEVELS.md) for details.
<a id="value-proposition"></a>
OJP helps elastic applications avoid connection storms, gives operators visibility into database pressure, and supports load-aware routing and optional slow/fast query segregation. See the [problem and solution](documents/targeted-problem/README.md) for context.

### Choose your next step

You do not need to understand OJP's implementation to use it. Choose the information that helps you make a decision or complete your task:

<a id="further-documents"></a>
| I want to… | Start here |
|---|---|
| Evaluate OJP — managers and architects | [Problem and solution](documents/targeted-problem/README.md) · [Introduction and suitability](documents/ebook/part1-chapter1-introduction.md) · [Support policy](SUPPORT.md) |
| Try OJP | [Quick start below](#quick-start) · [Full walkthrough](documents/ebook/part1-chapter3-quickstart.md) |
| Integrate an application | [Framework guides](documents/java-frameworks/README.md) |
| Deploy and operate OJP — ops teams and DBAs | [Docker](documents/configuration/DOCKER_DEPLOYMENT.md) · [Runnable JAR](documents/runnable-jar/README.md) · [Production guide](documents/monitoring/PRODUCTION_DEPLOYMENT_GUIDE.md) · [Telemetry](documents/telemetry/README.md) |
| Look up settings | [JDBC reference](documents/configuration/ojp-jdbc-configuration.md) · [Server reference](documents/configuration/ojp-server-configuration.md) |
| Configure high availability | [Multinode guide](documents/multinode/README.md) |
| Understand behaviour or contribute | [Optional flow diagrams](documents/designs/MAIN_FLOWS.md) · [Contributing](CONTRIBUTING.md) |
| Browse all documentation | [Documentation hub](documents/README.md) · [Ebook reading paths](documents/ebook/README.md#reading-paths) |

## Requirements

- **OJP JDBC Driver**: Java 11 or higher
- **OJP Server**: Java 25 or higher
- **JDBC databases tested**: PostgreSQL, MySQL, MariaDB, Oracle, SQL Server, DB2, and H2.
- **Other client implementations** have varying capabilities and tested coverage; see [client implementation levels](documents/multi-language-client-spec/CLIENT_IMPLEMENTATION_LEVELS.md).

## Test coverage

The repository contains **3,053 declared tests** across the Java, TypeScript, Go, Python, Ruby, Dart, .NET, and C++ suites, including C++ tests registered through CTest; database-backed integration tests exercise real database engines.

## Quick Start

This Docker example runs from a cloned repository on a Linux host with an existing database accessible to the server.

> **Disable application-level connection pooling** (including HikariCP). OJP manages backend pools on the server. [Framework guides](documents/java-frameworks/README.md) explain integration and runtime dependencies.

### 1. Start OJP Server (Docker)

> **JDBC drivers are external libraries.** Download and mount them; proprietary drivers require separate installation. A mount replaces the image's `ojp-libs` contents. See [external drivers and libraries](documents/configuration/DRIVERS_AND_LIBS.md).

```bash
# Download drivers first
mkdir -p ojp-libs
cd ojp-server
bash download-drivers.sh ../ojp-libs
cd ..

# Run with drivers mounted
docker run --rm -d \
  --network host \
  -v $(pwd)/ojp-libs:/opt/ojp/ojp-libs \
  rrobetti/ojp:1.2.0-M2-M1
```

The unsuffixed tag is the **Slim optimized distribution**. Use
`rrobetti/ojp:1.2.0-M2-full` for the **Full extensible distribution**, recommended
for third-party providers and plugins. Only the image tag changes; mounts and
configuration stay the same. See [image variants and tags](documents/configuration/DOCKER_DEPLOYMENT.md#image-variants).

**Alternative: Runnable JAR (No Docker)**

```bash
# Download OJP Server JAR from Maven Central
wget https://repo1.maven.org/maven2/org/openjproxy/ojp-server/1.2.0-M1/ojp-server-1.2.0-M2-M1.jar
chmod +x ojp-server-1.2.0-M2-M1.jar

# Download open source JDBC drivers
curl -LO https://raw.githubusercontent.com/Open-J-Proxy/ojp/main/ojp-server/download-drivers.sh
bash download-drivers.sh  # Downloads H2, PostgreSQL, MySQL, MariaDB to ojp-libs/
java -Duser.timezone=UTC -jar ojp-server-1.2.0-M2-M1.jar
```

📖 See [Executable JAR Setup Guide](documents/runnable-jar/README.md) for details.

### 2. Add OJP JDBC Driver to your project
```xml
<dependency>
    <groupId>org.openjproxy</groupId>
    <artifactId>ojp-jdbc-driver</artifactId>
    <version>1.2.0-M1</version>
</dependency>
```

### 3. Update your JDBC URL
Replace your existing connection URL by prefixing with `ojp[host:port]_`:

```java
// Before (PostgreSQL example)
"jdbc:postgresql://localhost:5432/mydb"

// After
"jdbc:ojp[localhost:1059]_postgresql://localhost:5432/mydb"
```
Use the ojp driver: `org.openjproxy.jdbc.Driver`

Supply database credentials through your application's secure configuration. For a full walkthrough and first query, see the [Quick Start Guide](documents/ebook/part1-chapter3-quickstart.md).

<a id="alternative-setup-executable-jar-no-docker"></a>
Without Docker, use the [Executable JAR Setup Guide](documents/runnable-jar/README.md); always start the server with `-Duser.timezone=UTC`.

## Documentation

Choose a task or audience in the [documentation hub](documents/README.md), or follow the [ebook reading paths](documents/ebook/README.md#reading-paths) for a longer explanation.

## Understand what happens

If you want to explore runtime behaviour, start with [executeQuery](documents/designs/EXECUTE_QUERY_FLOW.md), or choose an operation in the **[Simplified Flow Diagrams](documents/designs/MAIN_FLOWS.md)**. These are optional explanations, not prerequisites for evaluation, deployment, or use. Follow notes and source checkpoints only when your question needs that detail.

<a id="mixed-oltp--olap-workloads--enable-slow-query-segregation"></a>
<a id="mixed-oltp--olap-workloads-enable-slow-query-segregation"></a>
For mixed OLTP/OLAP workloads, see [Slow Query Segregation](documents/designs/SLOW_QUERY_SEGREGATION.md); it is disabled by default. The SQL enhancer is experimental, disabled by default, and not recommended for production.

<a id="contributing--developer-guide"></a>
To contribute, start with [CONTRIBUTING.md](CONTRIBUTING.md) and [source setup and testing](documents/code-contributions/setup_and_testing_ojp_source.md).

## Project information

<a id="vision"></a>
<a id="roadmap"></a>
[Roadmap and vision](ROADMAP.md) · [Support policy](SUPPORT.md) · [Releases](https://github.com/Open-J-Proxy/ojp/releases) · [License](LICENSE) · [Contributor recognition](documents/contributor-badges/contributor-recognition-program.md)

## Partners

| Logo                                                                                                                                                                                                                        | Description                                                                                                                                | Website |
|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------|---------|
| <a href="https://www.linkedin.com/in/devsjava/" target="_blank" rel="noopener"><img width="120px" height="120px" src="documents/images/comunidade_brasil_jug.jpeg" alt="Comunidade Brasil JUG" /></a>                       | Brazilian Java User Group connecting developers for knowledge sharing and professional networking.                                         | [linkedin.com/in/devsjava](https://www.linkedin.com/in/devsjava/) |
| <a href="https://github.com/switcherapi" target="_blank" rel="noopener"><img width="180px" src="https://github.com/switcherapi/switcherapi-assets/blob/master/logo/switcherapi_grey.png?raw=true" alt="Switcher API" /></a> | Feature management platform for managing features at scale with performance focus.                                                         | [github.com/switcherapi](https://github.com/switcherapi) |
| <a href="https://www.meterian.io/" target="_blank" rel="noopener"><img width="240px" src="https://www.meterian.io/images/brand/meterian_logo_blue.svg" alt="Meterian"  /></a>                                               | Application security platform that identifies vulnerabilities across open-source dependencies and application code.                        | [meterian.io](https://www.meterian.io/) |
| <a href="https://www.youtube.com/@cbrjar" target="_blank" rel="noopener"><img width="600px" src="/documents/images/cyberjar_logo.png" alt="CyberJAR"  /></a>                                                                | YouTube channel for Java developers covering frameworks, containers, and modern JVM topics.                                                | [youtube.com/@cbrjar](https://www.youtube.com/@cbrjar) |
| <a href="https://javachallengers.com/career-diagnosis" target="_blank" rel="noopener"><img width="150px" src="/documents/images/java_challengers_logo.jpeg" alt="Java Challengers" /></a>                                   | Helps developers go beyond coding, mastering Java fundamentals, building career confidence, and preparing for international opportunities. | [javachallengers.com](https://javachallengers.com/career-diagnosis) |
| <a href="https://omnifish.ee" target="_blank" rel="noopener"><img width="130px" src="/documents/images/omnifish_logo.png" alt="OmniFish" /></a>                                                                             | The team behind Eclipse GlassFish, delivering reliable opensource solutions with enterprise support.                                       | [omnifish.ee](https://omnifish.ee/) |
