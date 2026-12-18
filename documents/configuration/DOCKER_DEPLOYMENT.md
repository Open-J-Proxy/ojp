# OJP Server Docker Deployment Guide

This guide covers deploying OJP Server using Docker, including configuration options, JVM parameter customization, and production best practices.

## Table of Contents

- [Quick Start](#quick-start)
- [Passing JVM Parameters](#passing-jvm-parameters)
- [Environment Variables](#environment-variables)
- [Production Deployment](#production-deployment)
- [Examples](#examples)
- [Troubleshooting](#troubleshooting)

---

## Quick Start

> JDBC drivers are external to the server JAR. Release image builds populate
> `ojp-libs` with the open-source drivers downloaded by the build workflow.
> A mount at that path replaces those files, so include every required driver
> in the mounted directory. Proprietary drivers must be supplied separately.

> **Note**: Run the following commands from the root of the OJP repository (or any working directory of your choice). The `ojp-server/download-drivers.sh` script is included in the OJP repository.

**Step 1: Download drivers**:

```bash
# From the OJP repository root (or your chosen working directory):
mkdir -p ojp-libs
bash ojp-server/download-drivers.sh ./ojp-libs
```

**Step 2: Run OJP Server with drivers mounted**:

```bash
# Run from the same directory where ojp-libs was created
docker run -d \
  --name ojp-server \
  -p 1059:1059 \
  -p 9159:9159 \
  -v "$(pwd)/ojp-libs":/opt/ojp/ojp-libs \
  rrobetti/ojp:1.2.0-M2-M1
```

This starts the OJP Server with:
- **Port 1059**: gRPC server for database connections
- **Port 9159**: Prometheus metrics endpoint
- **Drivers**: loaded from the mounted `ojp-libs` directory (H2, PostgreSQL, MySQL, MariaDB if downloaded via script)
- **JVM defaults**: G1 GC and UTC are set through `JDK_JAVA_OPTIONS` for consistent date/time handling
- **Non-root user**: the server process runs as a dedicated `ojp` system user — ensure the mounted `ojp-libs` directory is readable by other users (default `755`/`644` permissions are sufficient)

---

## Image variants

**Slim** is the optimized distribution: its Java runtime is linked from the
modules detected in the server JAR. **Full** is the extensible distribution:
it contains the complete Temurin Java 25 JDK module set. Full is recommended
for arbitrary third-party JDBC drivers, pool providers and plugins. Both use
the same server JAR, Alpine base, entrypoint, non-root user and configuration;
switch by changing only the image tag and restarting the container.

For an illustrative `1.1.0` release:

| Docker Hub tag | Distribution |
|---|---|
| `1.1.0`, `1.1.0-slim` | Slim |
| `1.1.0-full` | Full |
| `latest`, `slim` | Latest stable Slim |
| `full` | Latest stable Full |

Stable aliases move only for non-LTS GA releases. Qualifier versions such as
`1.1.0-RC1` have corresponding `-slim` and `-full` tags but do not move stable
aliases. Existing unsuffixed tags retain Slim behavior. The variants are
available for releases that include this change; older releases may not have
the suffixed tags.

Slim cannot anticipate modules used only by external JARs, reflection or service
loading. If a provider fails with `ClassNotFoundException` or
`NoClassDefFoundError`, inspect the original stack trace and class name. For
JDK classes, check the owning module with `jdeps` on a matching JDK and try
Full; for third-party classes, install the missing dependency JAR in the same
external library directory. The diagnostic is a hint, not a complete dependency
analysis. Full does not supply third-party libraries or native dependencies.
Modules not resolved by the JVM by default (for example incubator modules)
may still require `--add-modules` through `JAVA_TOOL_OPTIONS`.

To build locally, package the server once, populate `ojp-server/ojp-libs`,
then run `docker build --target slim -t ojp:slim ojp-server` and
`docker build --target full -t ojp:full ojp-server`. For a custom optimized
image, use a matching Java 25 JDK's `jdeps --multi-release 25
--ignore-missing-deps --print-module-deps --class-path 'ojp-libs/*'
ojp-libs/provider.jar` for each provider and its dependencies, add the resulting
module names to the existing `jlink --add-modules` list in a local Dockerfile,
and test the actual provider. Include modules required dynamically as well;
`jdeps` cannot discover every reflective or service-loaded dependency.

See the [architecture analysis](../analysis/DOCKER_IMAGE_VARIANTS_ANALYSIS.md)
for build, release, measurement and Helm chart details.

---

## Passing JVM Parameters

### JVM defaults and overrides

The image defaults to `JDK_JAVA_OPTIONS="-XX:+UseG1GC -Duser.timezone=UTC"`.
To change either default, replace `JDK_JAVA_OPTIONS` with the complete set of
options you want:

```bash
docker run -d \
  --name ojp-server \
  -p 1059:1059 \
  -e JDK_JAVA_OPTIONS="-XX:+UseSerialGC -Duser.timezone=UTC -Xmx2g" \
  rrobetti/ojp:1.2.0-M2-M1
```

This replaces the entire variable, not just the changed option. Include G1
and/or UTC explicitly if you want to retain them. For example, replacing it
with `-XX:+UseG1GC -Duser.timezone=America/New_York` changes the JVM timezone,
but OJP requires UTC for consistent timestamp handling across databases and
clients. Changing away from UTC can cause incorrect date/time conversions.

The Java launcher reads `JDK_JAVA_OPTIONS` before the command line. The image
continues to set `ojp.libs.path` on that command line. Arguments after the
image name are passed to the application, not to the JVM.

### Adding options with JAVA_TOOL_OPTIONS

Use `JAVA_TOOL_OPTIONS` for additional, non-conflicting settings, such as heap
size, without replacing the image defaults:

#### Basic Example

```bash
docker run -d \
  --name ojp-server \
  -p 1059:1059 \
  -e JAVA_TOOL_OPTIONS="-Dfile.encoding=UTF-8" \
  rrobetti/ojp:1.2.0-M2-M1
```

#### Memory Configuration

Configure heap size and other memory settings:

```bash
docker run -d \
  --name ojp-server \
  -p 1059:1059 \
  -e JAVA_TOOL_OPTIONS="-Xmx2g -Xms1g" \
  rrobetti/ojp:1.2.0-M2-M1
```

#### Combined JVM Parameters

Combine multiple JVM parameters:

```bash
docker run -d \
  --name ojp-server \
  -p 1059:1059 \
  -e JAVA_TOOL_OPTIONS="-Xmx4g -Xms2g -Dfile.encoding=UTF-8" \
  rrobetti/ojp:1.2.0-M2-M1
```

`JAVA_TOOL_OPTIONS` is processed before `JDK_JAVA_OPTIONS`: a timezone set in
the image default wins over a conflicting value in `JAVA_TOOL_OPTIONS`, and
enabling a different GC in both variables can cause a "Multiple garbage
collectors selected" startup error. Replace `JDK_JAVA_OPTIONS` to change those
defaults; avoid conflicting settings across the two variables.

### Common JVM Parameters

#### Memory Settings

| Parameter | Description | Example |
|-----------|-------------|---------|
| `-Xmx` | Maximum heap size | `-Xmx4g` (4 GB) |
| `-Xms` | Initial heap size | `-Xms2g` (2 GB) |
| `-XX:MaxMetaspaceSize` | Maximum metaspace size | `-XX:MaxMetaspaceSize=512m` |
| `-XX:MetaspaceSize` | Initial metaspace size | `-XX:MetaspaceSize=256m` |

#### Garbage Collection

| Parameter | Description | Use Case |
|-----------|-------------|----------|
| `-XX:+UseG1GC` | Use G1 garbage collector | Default for most workloads |
| `-XX:+UseZGC` | Use Z garbage collector | Low-latency requirements (Java 17+) |
| `-XX:MaxGCPauseMillis` | Target max GC pause time | `-XX:MaxGCPauseMillis=200` |
| `-XX:G1HeapRegionSize` | G1 heap region size | `-XX:G1HeapRegionSize=32m` |

#### System Properties

| Parameter | Description | Example |
|-----------|-------------|---------|
| `-Dfile.encoding` | Character encoding | `-Dfile.encoding=UTF-8` |
| `-Duser.timezone` | Default timezone | `-Duser.timezone=UTC` |
| `-Duser.language` | Default language | `-Duser.language=en` |
| `-Duser.country` | Default country | `-Duser.country=US` |

> **Keep `-Duser.timezone=UTC`:** Include it when replacing `JDK_JAVA_OPTIONS`
> to ensure consistent date/time handling across databases and client timezones.

#### Debugging and Diagnostics

| Parameter | Description | Example |
|-----------|-------------|---------|
| `-agentlib:jdwp` | Enable remote debugging | `-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005` |
| `-XX:+HeapDumpOnOutOfMemoryError` | Create heap dump on OOM | `-XX:+HeapDumpOnOutOfMemoryError` |
| `-XX:HeapDumpPath` | Heap dump file path | `-XX:HeapDumpPath=/tmp/heapdump.hprof` |
| `-verbose:gc` | Verbose GC logging | `-verbose:gc` |

---

## Environment Variables

### OJP Configuration via Environment Variables

In addition to JVM parameters, OJP Server supports configuration through environment variables:

```bash
docker run -d \
  --name ojp-server \
  -p 8080:8080 \
  -p 9091:9091 \
  -e OJP_SERVER_PORT=8080 \
  -e OJP_PROMETHEUS_PORT=9091 \
  -e OJP_SERVER_LOGLEVEL=DEBUG \
  -e OJP_SERVER_VIRTUALTHREADS_ENABLED=true \
  -e OJP_SERVER_THREADPOOLSIZE=300 \
  rrobetti/ojp:1.2.0-M2-M1
```

See [ojp-server-configuration.md](ojp-server-configuration.md) for a complete list of available configuration options.

### Combining JAVA_TOOL_OPTIONS with OJP Environment Variables

You can use both approaches together:

```bash
docker run -d \
  --name ojp-server \
  -p 1059:1059 \
  -e JAVA_TOOL_OPTIONS="-Xmx4g -Xms2g -Dfile.encoding=UTF-8 -Duser.timezone=UTC" \
  -e OJP_SERVER_PORT=1059 \
  -e OJP_SERVER_LOGLEVEL=INFO \
  rrobetti/ojp:1.2.0-M2-M1
```

Ports can also be overridden via JVM system properties inside `JAVA_TOOL_OPTIONS`. The `-p` mapping must match whichever value the server actually binds to:

```bash
docker run -d \
  --name ojp-server \
  -p 3020:3020 \
  -e JAVA_TOOL_OPTIONS="-Xmx4g -Xms2g -Duser.timezone=UTC -Dojp.server.port=3020" \
  rrobetti/ojp:1.2.0-M2-M1
```

> **⚠️ Precedence:** JVM system properties (`-Dojp.server.port`) take precedence over environment variables (`OJP_SERVER_PORT`). If both are set, the JVM property wins and the server binds to that port — make sure the `-p` mapping reflects the effective value.

---

## Production Deployment

### Production-Ready Configuration

A production deployment example with appropriate JVM tuning:

```bash
docker run -d \
  --name ojp-server \
  --restart unless-stopped \
  -p 1059:1059 \
  -p 9159:9159 \
  -v /var/log/ojp:/var/log/ojp \
  -e JAVA_TOOL_OPTIONS="\
    -Xmx4g \
    -Xms2g \
    -XX:+UseG1GC \
    -XX:MaxGCPauseMillis=200 \
    -XX:+HeapDumpOnOutOfMemoryError \
    -XX:HeapDumpPath=/var/log/ojp/heapdump.hprof \
    -Dfile.encoding=UTF-8 \
    -Duser.timezone=UTC" \
  -e OJP_SERVER_PORT=1059 \
  -e OJP_PROMETHEUS_PORT=9159 \
  -e OJP_SERVER_VIRTUALTHREADS_ENABLED=true \
  -e OJP_SERVER_THREADPOOLSIZE=300 \
  -e OJP_SERVER_LOGLEVEL=INFO \
  -e OJP_SERVER_LOG_FILE=/var/log/ojp/server.log \
  -e OJP_SERVER_LOG_MAXHISTORY=90 \
  -e OJP_SERVER_ALLOWEDIPS="10.0.0.0/8" \
  rrobetti/ojp:1.2.0-M2-M1
```

### Docker Compose

Create a `docker-compose.yml` file:

```yaml
version: '3.8'

services:
  ojp-server:
    image: rrobetti/ojp:1.2.0-M2-M1
    container_name: ojp-server
    restart: unless-stopped
    ports:
      - "1059:1059"
      - "9159:9159"
    environment:
      JAVA_TOOL_OPTIONS: >-
        -Xmx4g
        -Xms2g
        -XX:+UseG1GC
        -XX:MaxGCPauseMillis=200
        -XX:+HeapDumpOnOutOfMemoryError
        -XX:HeapDumpPath=/var/log/ojp/heapdump.hprof
        -Dfile.encoding=UTF-8
        -Duser.timezone=UTC
      OJP_SERVER_PORT: 1059
      OJP_PROMETHEUS_PORT: 9159
      OJP_SERVER_VIRTUALTHREADS_ENABLED: "true"
      OJP_SERVER_THREADPOOLSIZE: 300
      OJP_SERVER_LOGLEVEL: INFO
      OJP_SERVER_LOG_FILE: /var/log/ojp/server.log
      OJP_SERVER_LOG_MAXHISTORY: 90
      OJP_SERVER_ALLOWEDIPS: "10.0.0.0/8"
    volumes:
      - ojp-logs:/var/log/ojp
    healthcheck:
      test: ["CMD", "curl", "-f", "http://localhost:9159/metrics"]
      interval: 30s
      timeout: 10s
      retries: 3
      start_period: 40s

volumes:
  ojp-logs:
    driver: local
```

Start with:
```bash
docker-compose up -d
```

### Health Checks

Monitor container health:

```bash
# Check if container is running
docker ps | grep ojp-server

# View logs
docker logs ojp-server

# Check metrics endpoint
curl http://localhost:9159/metrics

# Follow logs in real-time
docker logs -f ojp-server
```

---

## Examples

### Example 1: Development Environment

```bash
docker run -d \
  --name ojp-dev \
  -p 1059:1059 \
  -e JAVA_TOOL_OPTIONS="-Xmx1g -Xms512m -Duser.timezone=UTC" \
  -e OJP_SERVER_LOGLEVEL=DEBUG \
  rrobetti/ojp:1.2.0-M2-M1
```

### Example 2: High-Memory Production Server

```bash
docker run -d \
  --name ojp-prod \
  --restart unless-stopped \
  -p 1059:1059 \
  -p 9159:9159 \
  -e JAVA_TOOL_OPTIONS="-Xmx16g -Xms8g -Dfile.encoding=UTF-8" \
  -e OJP_SERVER_VIRTUALTHREADS_ENABLED=true \
  -e OJP_SERVER_THREADPOOLSIZE=500 \
  -e OJP_SERVER_LOGLEVEL=INFO \
  -e OJP_SERVER_ALLOWEDIPS="10.0.0.0/8,172.16.0.0/12" \
  rrobetti/ojp:1.2.0-M2-M1
```

### Example 3: Remote Debugging

```bash
docker run -d \
  --name ojp-debug \
  -p 1059:1059 \
  -p 5005:5005 \
  -e JAVA_TOOL_OPTIONS="-Duser.timezone=UTC -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005" \
  -e OJP_SERVER_LOGLEVEL=DEBUG \
  rrobetti/ojp:1.2.0-M2-M1
```

Connect your IDE debugger to `localhost:5005`.

### Example 4: Low-Latency Configuration

For applications requiring low latency:

```bash
docker run -d \
  --name ojp-lowlatency \
  -p 1059:1059 \
  -e JDK_JAVA_OPTIONS="-Xmx8g -Xms8g -XX:+UseZGC -Dfile.encoding=UTF-8 -Duser.timezone=UTC" \
  -e OJP_SERVER_VIRTUALTHREADS_ENABLED=true \
  -e OJP_SERVER_THREADPOOLSIZE=400 \
  rrobetti/ojp:1.2.0-M2-M1
```

### Example 5: Adding Proprietary Drivers

To add proprietary JDBC drivers (Oracle, SQL Server, DB2), use a volume mount:

```bash
# Create libs directory and download open source drivers
mkdir -p ojp-libs
cd ojp-server
bash download-drivers.sh ../ojp-libs
cd ..

# Add proprietary drivers
cp ~/Downloads/ojdbc11.jar ojp-libs/
cp ~/Downloads/mssql-jdbc-12.jar ojp-libs/

# Run with volume mount
docker run -d \
  --name ojp-custom \
  -p 1059:1059 \
  -v $(pwd)/ojp-libs:/opt/ojp/ojp-libs \
  -e JAVA_TOOL_OPTIONS="-Xmx4g -Xms2g -Dfile.encoding=UTF-8 -Duser.timezone=UTC" \
  rrobetti/ojp:1.2.0-M2-M1
```

---

## Troubleshooting

### Verify JAVA_TOOL_OPTIONS is Applied

Check the container logs to confirm JVM parameters are picked up:

```bash
docker logs ojp-server 2>&1 | head -5
```

You should see:
```
Picked up JAVA_TOOL_OPTIONS: -Xmx4g -Xms2g -Dfile.encoding=UTF-8 -Duser.timezone=UTC
```

### Check Memory Settings

```bash
# View memory usage
docker stats ojp-server

# Exec into container and check Java process
docker exec ojp-server ps aux | grep java
```

### Container Won't Start

1. Check logs for errors:
```bash
docker logs ojp-server
```

2. Verify ports are available:
```bash
netstat -tuln | grep -E '1059|9159'
```

3. Test with minimal configuration:
```bash
docker run --rm rrobetti/ojp:1.2.0-M2-M1
```

### Out of Memory Errors

If you see `OutOfMemoryError`:

1. Increase heap size:
```bash
-e JAVA_TOOL_OPTIONS="-Xmx8g -Xms4g"
```

2. Enable heap dumps for analysis:
```bash
-e JAVA_TOOL_OPTIONS="-Xmx4g -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/tmp/heapdump.hprof"
```

3. Mount volume to preserve heap dump:
```bash
-v /host/path:/tmp
```

### Performance Issues

1. Enable GC logging:
```bash
-e JAVA_TOOL_OPTIONS="-Xmx4g -verbose:gc -Xlog:gc*:file=/var/log/ojp/gc.log"
```

2. If needed, disable virtual threads and increase platform thread pool:
```bash
-e OJP_SERVER_VIRTUALTHREADS_ENABLED=false
-e OJP_SERVER_THREADPOOLSIZE=500
```

3. Tune garbage collection:
```bash
-e JAVA_TOOL_OPTIONS="-Xmx4g -XX:+UseG1GC -XX:MaxGCPauseMillis=100"
```

---

## Additional Resources

- **[OJP Server Configuration Guide](ojp-server-configuration.md)** - Complete configuration reference
- **[Kubernetes Deployment](../ebook/part1-chapter3a-kubernetes-helm.md)** - Deploy to Kubernetes with Helm
- **[Driver Configuration](DRIVERS_AND_LIBS.md)** - JDBC driver setup
- **[SSL/TLS Configuration](ssl-tls-certificate-placeholders.md)** - Certificate configuration

---

## Support

For issues or questions:
- GitHub Issues: https://github.com/Open-J-Proxy/ojp/issues
- Documentation: https://github.com/Open-J-Proxy/ojp/tree/main/documents
