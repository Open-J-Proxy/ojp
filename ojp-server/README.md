## Docker Image

The image is a custom Alpine JRE built with `jlink` (only the modules required by OJP), bringing the final image size to **128MB**.

The build is a single multi-stage `Dockerfile`: Stage 1 runs `jlink` to produce the custom JRE, Stage 2 copies it alongside the fat JAR and JDBC drivers into a minimal Alpine image. The server process runs as a dedicated non-root `ojp` user.

### Build the image locally

```bash
cd ojp-server && ./docker-build.sh
```

This will:
1. Build the fat JAR via Maven
2. Run `docker build` using the multi-stage `Dockerfile`

The image copies whatever is in `ojp-libs/` at build time. Use `download-drivers.sh` to populate it with the open source drivers you want before building:

```bash
./download-drivers.sh ./ojp-libs
```

### Run locally

```bash
docker run -p 1059:1059 rrobetti/ojp:<version>
```

### Build and push to Docker Hub

PS: Only authorized users.

```bash
docker login
cd ojp-server && ./docker-build.sh push
```

### Run with JVM parameters

The image defaults to G1 GC and UTC via `JDK_JAVA_OPTIONS`. Add independent
settings using `JAVA_TOOL_OPTIONS`:

```bash
docker run -d \
  -p 1059:1059 \
  -e JAVA_TOOL_OPTIONS="-Xmx4g -Xms2g -Dfile.encoding=UTF-8" \
  rrobetti/ojp:<version>
```

To change the collector, replace `JDK_JAVA_OPTIONS` instead, including the UTC
timezone needed for consistent date/time handling:

```bash
docker run -p 1059:1059 \
  -e JDK_JAVA_OPTIONS="-XX:+UseSerialGC -Duser.timezone=UTC" \
  rrobetti/ojp:<version>
```

Replacing `JDK_JAVA_OPTIONS` removes all its image defaults; include each
default you want to keep. See the Docker Deployment Guide for precedence and
timezone details.

### Verify the image (integration test)

The `docker-build` Maven profile builds the image and runs `OjpDockerImageIT`, which checks startup and JVM defaults and overrides. Requires `ojp-libs/` to be populated and Docker daemon to be running.

```bash
# Optional: populate ojp-libs with open source drivers first
./download-drivers.sh ./ojp-libs

mvn verify -pl ojp-server -am -Pdocker-build
```

For comprehensive Docker deployment examples and configuration options, see the **[Docker Deployment Guide](../documents/configuration/DOCKER_DEPLOYMENT.md)**.
