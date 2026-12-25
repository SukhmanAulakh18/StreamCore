# Build context: the repository root (docker build -f demo-producer/Dockerfile .)

FROM gradle:8.14.3-jdk21@sha256:21bd311ed01360c189b8870c6b6e988199ff10f72d445d02fb39d3cff9da91d7 AS build
WORKDIR /src
COPY settings.gradle.kts ./
COPY gradle/libs.versions.toml gradle/
COPY engine/build.gradle.kts engine/
COPY control-plane/build.gradle.kts control-plane/
COPY demo-producer/build.gradle.kts demo-producer/
# Dependencies first, in their own layer (see control-plane/Dockerfile).
RUN gradle :demo-producer:resolveDependencies --no-daemon
COPY demo-producer/src demo-producer/src
RUN gradle :demo-producer:installDist --offline --no-daemon

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
# The pinned base image lags its Alpine security fixes, so upgrade its packages at build time. This trades a fully
# reproducible image for current fixes; the CI image scan reports what remains.
RUN apk upgrade --no-cache && adduser -D -u 10001 streamcore
USER 10001
WORKDIR /app
COPY --from=build /src/demo-producer/build/install/demo-producer /app
ENTRYPOINT ["/app/bin/demo-producer"]
