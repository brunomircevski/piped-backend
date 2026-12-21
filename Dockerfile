# syntax=docker/dockerfile:1
#
# Drop-in replacement for the official Piped backend image (1337kavin/piped).
# The backend source lives in backend/ (upstream TeamPiped/Piped-Backend vendored
# as a git subtree, plus our fixes and up-to-date NewPipeExtractor).
#
# Build:  docker build -t piped-backend .
# Run:    docker run -v ./config.properties:/app/config.properties:ro -p 8080:8080 ghcr.io/brunomircevski/piped-backend

FROM eclipse-temurin:21-jdk AS build

WORKDIR /app/

COPY backend/ /app/

RUN --mount=type=cache,target=/root/.gradle/caches/ \
    ./gradlew shadowJar --no-daemon

FROM eclipse-temurin:21-jre

# Links the GHCR package to this repository.
LABEL org.opencontainers.image.source=https://github.com/brunomircevski/piped-backend

RUN --mount=type=cache,target=/var/cache/apt/ \
    apt-get update && \
    apt-get install -y --no-install-recommends \
        curl \
    && \
    apt-get clean && \
    rm -rf /var/lib/apt/lists/*

WORKDIR /app/

ARG VERSION=dev

COPY backend/hotspot-entrypoint.sh backend/docker-healthcheck.sh /
COPY --from=build /app/build/libs/piped-1.0-all.jar /app/piped.jar
RUN printf '%s\n' "$VERSION" > /app/VERSION

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=10s --start-period=30s --retries=3 CMD /docker-healthcheck.sh
ENTRYPOINT ["/hotspot-entrypoint.sh"]
