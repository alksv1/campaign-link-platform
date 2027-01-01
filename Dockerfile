# syntax=docker/dockerfile:1
FROM --platform=$BUILDPLATFORM eclipse-temurin:21-jdk-jammy AS builder
WORKDIR /workspace
COPY .mvn/ .mvn/
COPY --chmod=755 mvnw ./
COPY pom.xml ./
COPY campaign-link-common/ campaign-link-common/
COPY short-link-service/ short-link-service/
COPY campaign-service/ campaign-service/
COPY gateway/ gateway/
# Build the reactor once. All three Compose builds share this layer.
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    ./mvnw -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-alpine AS runtime-base
RUN apk add --no-cache curl tzdata \
    && addgroup -S app && adduser -S -G app -h /app -H app
WORKDIR /app
ARG SERVICE_MODULE=short-link-service
ENV TZ=Asia/Shanghai SERVER_PORT=8080
USER app
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=5 \
    CMD curl -fsS "http://127.0.0.1:${SERVER_PORT}/actuator/health" || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]

# Tag builds use the same verified JARs distributed on GitHub Releases.
FROM runtime-base AS release
COPY release-assets/${SERVICE_MODULE}-*.jar /app/app.jar

FROM runtime-base AS runtime
COPY --from=builder /workspace/${SERVICE_MODULE}/target/*.jar /app/app.jar
