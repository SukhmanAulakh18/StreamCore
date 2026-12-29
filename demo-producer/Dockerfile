# Build context: the repository root (docker build -f demo-producer/Dockerfile .)

# The build stage runs on the builder's own platform (a jar is portable), so a multi-arch build emulates only the
# runtime stage.
FROM --platform=$BUILDPLATFORM gradle:9.9.4-jdk21@sha256:19299915aea1616dbc8d366516f60ca5f7c0d6f150b36146c9ba00bb801e2ed2 AS build
WORKDIR /src
COPY settings.gradle.kts gradle.properties ./
COPY gradle/libs.versions.toml gradle/verification-metadata.xml gradle/
# Gradle 9 refuses to configure an included module without its folder; these modules are not needed here.
RUN mkdir lab lab-sample bench loadgen client cli
COPY engine/build.gradle.kts engine/
COPY control-plane/build.gradle.kts control-plane/
COPY demo-producer/build.gradle.kts demo-producer/
# Dependencies first, in their own layer (see control-plane/Dockerfile).
RUN gradle :demo-producer:resolveDependencies --no-daemon
COPY demo-producer/src demo-producer/src
# The release sets the version (--build-arg VERSION=x.y.z, ADR-0025). Empty keeps gradle.properties.
ARG VERSION=""
RUN gradle :demo-producer:installDist ${VERSION:+-Pversion="$VERSION"} --offline --no-daemon

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
# The pinned base image lags its Alpine security fixes, so upgrade its packages at build time. This trades a fully
# reproducible image for current fixes; the CI image scan reports what remains.
RUN apk upgrade --no-cache && adduser -D -u 10001 streamcore
USER 10001
WORKDIR /app
COPY --from=build /src/demo-producer/build/install/demo-producer /app
ENTRYPOINT ["/app/bin/demo-producer"]
