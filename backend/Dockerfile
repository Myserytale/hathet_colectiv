# Multi-stage Dockerfile for PulseVenue Java 21 Backend (Owner: DevOps - #52 / Phase 2)
FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /app/backend

# Dependencies first so source edits reuse the cached layer.
COPY pom.xml ./
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q package

# glibc-based JRE: h3-java ships native libraries built against glibc (not Alpine/musl).
FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app

RUN groupadd --system pulsevenue && useradd --system --gid pulsevenue pulsevenue
COPY --from=builder --chown=pulsevenue:pulsevenue /app/backend/target/pulsevenue-backend.jar ./app.jar
USER pulsevenue

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
