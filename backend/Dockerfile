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

# Build executable Spring Boot JAR and extract layered layout for faster startup + AppCDS.
RUN ./mvnw -B -DskipTests package \
    && java -Djarmode=tools -jar target/backend-*.jar extract --destination /workspace/extracted --force \
    && mv /workspace/extracted/backend-*.jar /workspace/extracted/app.jar

# ==============================================================================
# Stage 2 — Minimal non-root Java 21 JRE runtime image with AppCDS
# ==============================================================================
FROM eclipse-temurin:21.0.13.1_2-jre-alpine-3.24 AS runtime

LABEL org.opencontainers.image.title="OBSTRIX Backend" \
      org.opencontainers.image.description="Spring Boot 4 / Java 21 API for OBSTRIX object storage"

# Create dedicated unprivileged system user and group (no login shell).
RUN addgroup -S -g 10001 obstrix \
    && adduser -S -D -H -u 10001 -G obstrix -s /sbin/nologin obstrix

WORKDIR /app

# Copy dependency libs separately from app JAR to maximize Docker layer caching.
COPY --from=builder --chown=obstrix:obstrix /workspace/extracted/lib/ /app/lib/
COPY --from=builder --chown=obstrix:obstrix /workspace/extracted/app.jar /app/app.jar

# Build-time AppCDS archive (no database or real secrets required; training env vars are ephemeral).
RUN MFA_ENCRYPTION_KEY_ID=cds-build \
    MFA_ENCRYPTION_KEY="$(head -c 32 /dev/urandom | base64 | tr -d '\n')" \
    RATE_LIMIT_HMAC_SECRET="$(head -c 32 /dev/urandom | base64 | tr -d '\n')" \
    java -XX:ArchiveClassesAtExit=/app/app.jsa \
         -Dspring.context.exit=onRefresh \
         -jar /app/app.jar \
         --spring.main.banner-mode=off \
         --spring.jmx.enabled=false \
         --spring.flyway.enabled=false \
         --spring.jpa.hibernate.ddl-auto=none \
         --spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
         --spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect \
         --spring.datasource.url=jdbc:postgresql://127.0.0.1:1/cds \
         --spring.datasource.username=cds \
         --spring.datasource.password=cds \
         --spring.datasource.hikari.initialization-fail-timeout=-1 \
         --spring.datasource.hikari.connection-timeout=250 \
         --spring.datasource.hikari.minimum-idle=0 \
         --spring.main.register-shutdown-hook=false \
         --storage.s3.enabled=false \
         --malware.scan.enabled=false \
         --app.cleanup.enabled=false \
         --app.bulk.worker-enabled=false \
         --app.multipart.worker-enabled=false \
         --malware.scan.worker-enabled=false \
         --app.security-monitoring.worker-enabled=false \
         --app.rate-limit.cleanup-enabled=false \
         --spring.session.jdbc.cleanup-cron=- \
         --app.sharing.redemption-cleanup-enabled=false \
         --server.port=0 \
    && chown obstrix:obstrix /app/app.jsa

USER 10001:10001

ENV SERVER_PORT=8080 \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=70.0 -XX:InitialRAMPercentage=25.0 -XX:SharedArchiveFile=/app/app.jsa -XX:TieredStopAtLevel=1 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/./urandom"

EXPOSE 8080

# Probe Spring Boot Actuator liveness endpoint inside the container.
HEALTHCHECK --interval=10s --timeout=5s --start-period=40s --retries=6 \
    CMD wget -qO- "http://127.0.0.1:${SERVER_PORT}/actuator/health" | grep -q '"status":"UP"' || exit 1

# Use exec form via shell expansion so SIGTERM reaches the JVM directly for graceful shutdown.
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
