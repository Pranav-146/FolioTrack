# Multi-stage build: the JDK + Maven toolchain stays in the build stage; the final image only has a JRE and the jar.
# Base images are pinned by tag (readable, and what Dependabot bumps) and by digest (a tag can be re-pushed;
# the digest can't, so a rebuild gets exactly the same base).

# ---- Build stage ----
FROM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS build
WORKDIR /workspace

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY src/ src/

# The cache mount keeps ~/.m2 between builds without baking it into a layer.
# Tests are skipped here because CI already ran them in `./mvnw verify`; this stage only packages.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -DskipTests package

# ---- Runtime stage ----
FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89

# Take Alpine's security fixes that are newer than the base image (Trivy: 15 high in its OS packages before,
# 0 after). Tradeoff: the digest still pins the base, but the upgraded packages depend on the day of the build.
# Run as an unprivileged user: if the app is ever compromised, the attacker isn't root in the container
RUN apk upgrade --no-cache && addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build /workspace/target/foliotrack-*.jar app.jar
USER app

EXPOSE 8080
# Size the heap from the container's memory limit (mem_limit in docker-compose.yml), not the host's.
# On OutOfMemoryError exit instead of limping on half-broken; the restart policy then starts a clean JVM.
# The health check lives in docker-compose.yml (busybox wget, already in this image), not here.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
