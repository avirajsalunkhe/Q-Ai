# syntax=docker/dockerfile:1
# Build context: repository root (the backend's test resources reference packages/contracts).
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY packages/contracts/schemas packages/contracts/schemas
COPY backend/.mvn backend/.mvn
COPY backend/mvnw backend/pom.xml backend/lockfile.json backend/
WORKDIR /src/backend
RUN chmod +x mvnw && ./mvnw -B -q dependency:go-offline
COPY backend/src src
# Tests run in CI / scripts/verify; the image build only packages.
RUN ./mvnw -B -q package -DskipTests && cp target/qai-backend-*.jar /src/app.jar

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
    && groupadd --system qai && useradd --system --gid qai --home /app qai \
    && mkdir -p /data/storage /data/workspace && chown qai:qai /data/storage /data/workspace
WORKDIR /app
COPY --from=build /src/app.jar app.jar
USER qai
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
