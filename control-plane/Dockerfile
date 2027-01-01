# Build context: the repository root (docker build -f control-plane/Dockerfile .)
# The two build stages run on the builder's own platform (their output, static files and a jar, is portable), so a
# multi-arch build emulates only the runtime stage. --build-arg VERSION=x.y.z sets the release version (ADR-0025).

FROM --platform=$BUILDPLATFORM node:24-alpine@sha256:deb5d6677935319519001805859a80efb24b45a7e9e291f574809f3b938eba6f AS console
WORKDIR /console
COPY console/package.json console/package-lock.json ./
RUN npm ci
COPY console/ ./
RUN npm run build

# The image's own Gradle (the wrapper's version, 9.9.4) is used so the build does not download a
# distribution.
FROM --platform=$BUILDPLATFORM gradle:9.9.4-jdk21@sha256:19299915aea1616dbc8d366516f60ca5f7c0d6f150b36146c9ba00bb801e2ed2 AS build
WORKDIR /src
COPY settings.gradle.kts gradle.properties ./
COPY gradle/libs.versions.toml gradle/verification-metadata.xml gradle/
# Gradle 9 refuses to configure an included module without its folder; these modules are not needed here.
RUN mkdir bench loadgen client cli
COPY engine/build.gradle.kts engine/
COPY control-plane/build.gradle.kts control-plane/
COPY demo-producer/build.gradle.kts demo-producer/
COPY lab/build.gradle.kts lab/
COPY lab-sample/build.gradle.kts lab-sample/
# Dependencies first, in their own layer: it is rebuilt only when a build file changes, and CI caches it between
# runs, so a source change does not download anything from Maven Central again.
# Each module resolves its own classpaths, which can pick other versions than the control plane's.
RUN gradle :lab-sample:resolveDependencies :lab:resolveDependencies :control-plane:resolveDependencies --no-daemon
# The control plane embeds the lab library (and its sample consumer) to run experiments.
COPY lab/src/main lab/src/main
COPY lab-sample/src/main lab-sample/src/main
COPY control-plane/src control-plane/src
# Bundled into the jar by processResources.
COPY docs/runbooks/kafka-incidents.md docs/runbooks/
COPY docs/api/openapi.yaml docs/api/
COPY --from=console /console/dist /console/dist
# Declared here so that a new version does not invalidate the dependency layer above. Empty keeps gradle.properties.
ARG VERSION=""
RUN gradle :control-plane:bootJar -PconsoleDist=/console/dist ${VERSION:+-Pversion="$VERSION"} --offline --no-daemon

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
# The pinned base image lags its Alpine security fixes, so upgrade its packages at build time. This trades a fully
# reproducible image for current fixes; the CI image scan reports what remains.
RUN apk upgrade --no-cache && adduser -D -u 10001 streamcore
USER 10001
WORKDIR /app
COPY --from=build /src/control-plane/build/libs/control-plane.jar /app/app.jar
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
  CMD wget -qO- http://127.0.0.1:8080/health/ready || exit 1
ENTRYPOINT ["java","-XX:MaxRAMPercentage=75","-jar","/app/app.jar"]
