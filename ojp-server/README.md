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

### Experimental Maven image build

The `slim-jre-image` profile configures version 0.0.3 of the Slim JRE Maven
plugin. It is an opt-in pilot; CI and releases continue to use the Dockerfile
until image compatibility is verified. In particular, the plugin requires a
musl Java 25 JDK with matching `jmods`; the current Alpine JDK image does not
include them. The profile omits build-only `jmods` from the full image.
Version 0.0.3 can fail runtime validation when `JAVA_TOOL_OPTIONS` is set;
see [plugin issue #11](https://github.com/Open-J-Proxy/slim-jre-maven-plugin/issues/11).
It also materializes runtime symlinks, duplicating files and increasing the
exported filesystem size; see
[plugin issue #15](https://github.com/Open-J-Proxy/slim-jre-maven-plugin/issues/15).
Do not publish pilot images as replacements until all image and release
compatibility checks pass.

From the repository root, build and install the server and its reactor
dependencies with the usual JDK, populate `ojp-libs/`, and build the base
containing the `ojp` user:

```bash
./mvnw install -pl ojp-server -am -DskipTests -Dgpg.skip=true
bash ojp-server/download-drivers.sh ojp-server/ojp-libs
docker build -f ojp-server/Dockerfile.image-base -t ojp-image-base:local ojp-server
```

In a Linux environment running a matching Alpine Java 25 JDK with `jmods` and
access to the installed Maven artifacts and Docker daemon, assemble archives:

```bash
./mvnw -f ojp-server/pom.xml -Pslim-jre-image \
  org.openjproxy:slim-jre-maven-plugin:0.0.3:buildTar
docker load -i ojp-server/target/slim-jre-images/slim.tar
docker load -i ojp-server/target/slim-jre-images/full.tar
```

This creates `ojp-image-pilot:<version>` and its `-slim` alias, plus the
`-full` image. Override `ojp.image.repository` and `ojp.image.tag` as needed;
do not use production tags for testing. The build does not push images.

For comprehensive Docker deployment examples and configuration options, see the **[Docker Deployment Guide](../documents/configuration/DOCKER_DEPLOYMENT.md)**.
