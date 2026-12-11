ARG BASE_IMAGE_REGISTRY=docker.io/library

# Stage 1: Build custom JRE with jlink
# jdeps analyses the fat JAR to compute the exact set of JDK modules required,
# so the module list never drifts out of sync when new dependencies are added.
FROM ${BASE_IMAGE_REGISTRY}/eclipse-temurin:25-jdk-alpine AS jre-build

COPY target/ojp-server-*.jar /tmp/
COPY ojp-libs/ /tmp/ojp-libs/

RUN SERVER_JAR=$(find /tmp -maxdepth 1 -type f -name 'ojp-server-*.jar' \
        ! -name '*-sources.jar' ! -name '*-javadoc.jar' -print -quit) && \
    test -n "$SERVER_JAR" && \
    mv "$SERVER_JAR" /tmp/ojp-server.jar && \
    if [ -f /tmp/ojp-libs/ojp-plugin-sql-enhancer.jar ]; then \
        MODULES=$(jdeps --ignore-missing-deps --print-module-deps /tmp/ojp-server.jar /tmp/ojp-libs/ojp-plugin-sql-enhancer.jar); \
    else \
        MODULES=$(jdeps --ignore-missing-deps --print-module-deps /tmp/ojp-server.jar); \
    fi && \
    jlink \
        --add-modules ${MODULES} \
        --strip-debug \
        --no-man-pages \
        --no-header-files \
        --compress=zip-6 \
        --output /custom-jre

# This distribution has no jmods; linking every module (notably jdk.jlink)
# is not supported. Retain the JDK to make its entire module set available.
FROM ${BASE_IMAGE_REGISTRY}/eclipse-temurin:25-jdk-alpine AS full-jre-build

FROM ${BASE_IMAGE_REGISTRY}/alpine:3.21 AS runtime

ENV JAVA_HOME=/opt/java
ENV PATH="${JAVA_HOME}/bin:${PATH}"
ENV JDK_JAVA_OPTIONS="-XX:+UseG1GC -Duser.timezone=UTC"

RUN addgroup -S ojp && adduser -S ojp -G ojp && \
    mkdir -p /opt/ojp && chown ojp:ojp /opt/ojp

WORKDIR /opt/ojp

COPY --chown=ojp:ojp ojp-libs/ /opt/ojp/ojp-libs/
COPY --from=jre-build --chown=ojp:ojp /tmp/ojp-server.jar /opt/ojp/ojp-server.jar

USER ojp

ENTRYPOINT ["java", \
    "-Dojp.libs.path=/opt/ojp/ojp-libs", \
    "-jar", "/opt/ojp/ojp-server.jar"]

FROM runtime AS full
COPY --from=full-jre-build /opt/java/openjdk $JAVA_HOME

# Keep the default target compatible with existing Docker builds.
FROM runtime AS slim
COPY --from=jre-build /custom-jre $JAVA_HOME
