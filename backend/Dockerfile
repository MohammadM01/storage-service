# syntax=docker/dockerfile:1

# ==============================================================================
# Stage 1 — Build backend JAR using Eclipse Temurin JDK 21 & Maven Wrapper
# ==============================================================================
FROM eclipse-temurin:21.0.13.1_2-jdk-alpine-3.24 AS builder

WORKDIR /workspace

# Copy Maven Wrapper and POM first to maximize dependency layer caching.
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./

# Normalize potential Windows CRLF endings on wrapper files before executing on Linux.
RUN sed -i 's/\r$//' mvnw .mvn/wrapper/maven-wrapper.properties \
    && chmod +x mvnw \
    && ./mvnw -B -DskipTests dependency:go-offline

# Copy application source only after dependencies are cached.
COPY src/main/ src/main/

# Build executable Spring Boot JAR without bundling test classes or credentials.
RUN ./mvnw -B -DskipTests package \
    && mv target/backend-*.jar /workspace/app.jar

# ==============================================================================
# Stage 2 — Minimal non-root Java 21 JRE runtime image
# ==============================================================================
FROM eclipse-temurin:21.0.13.1_2-jre-alpine-3.24 AS runtime

LABEL org.opencontainers.image.title="OBSTRIX Backend" \
      org.opencontainers.image.description="Spring Boot 4 / Java 21 API for OBSTRIX object storage"

# Create dedicated unprivileged system user and group (no login shell).
RUN addgroup -S -g 10001 obstrix \
    && adduser -S -D -H -u 10001 -G obstrix -s /sbin/nologin obstrix

WORKDIR /app

COPY --from=builder --chown=obstrix:obstrix /workspace/app.jar /app/app.jar

USER 10001:10001

ENV SERVER_PORT=8080 \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=70.0 -XX:InitialRAMPercentage=25.0 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom"

EXPOSE 8080

# Probe Spring Boot Actuator liveness endpoint inside the container.
HEALTHCHECK --interval=10s --timeout=5s --start-period=40s --retries=6 \
    CMD wget -qO- "http://127.0.0.1:${SERVER_PORT}/actuator/health" | grep -q '"status":"UP"' || exit 1

# Use exec form via shell expansion so SIGTERM reaches the JVM directly for graceful shutdown.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
