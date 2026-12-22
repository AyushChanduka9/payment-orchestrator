# One Dockerfile for both Spring Boot services; pick one with --build-arg SERVICE=payments-api|payments-worker.
# Build context is the repository root (the services depend on libs/).

# The official Gradle image (same version as gradle/wrapper) instead of ./gradlew: the wrapper's own
# download failed inside Docker Desktop's build network even though curl worked.
FROM gradle:9.9.4-jdk21 AS build
WORKDIR /src
COPY settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY libs libs
COPY db/checks db/checks
COPY services services
ARG SERVICE
RUN gradle --no-daemon :services:${SERVICE}:bootJar

FROM eclipse-temurin:21-jre
ARG OTEL_VERSION=2.34.0
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
# OpenTelemetry Java agent: auto-instruments HTTP, JDBC and Redis, and puts trace_id into the log MDC.
RUN mkdir -p /opt/otel && curl -fsSL -o /opt/otel/opentelemetry-javaagent.jar https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v${OTEL_VERSION}/opentelemetry-javaagent.jar && chmod 644 /opt/otel/opentelemetry-javaagent.jar
ARG SERVICE
COPY --from=build /src/services/${SERVICE}/build/libs/app.jar /app/app.jar
RUN useradd --system --no-create-home app
USER app
ENV JAVA_TOOL_OPTIONS="-javaagent:/opt/otel/opentelemetry-javaagent.jar -XX:MaxRAMPercentage=75"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
