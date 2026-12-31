# syntax=docker/dockerfile:1

FROM eclipse-temurin:21-jdk-jammy AS builder
WORKDIR /workspace

# Copy Maven wrapper and POM first to leverage Docker layer caching for dependencies
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN sed -i 's/\r$//' mvnw \
    && chmod +x mvnw \
    && ./mvnw -B dependency:go-offline

# Copy source code and build the executable Spring Boot JAR
COPY src/ src/
RUN ./mvnw -B -DskipTests package \
    && JAR_FILES="$(find target -maxdepth 1 -type f -name '*.jar' ! -name '*.original')" \
    && [ "$(printf '%s\n' "${JAR_FILES}" | wc -l)" -eq 1 ] \
    && [ -f "${JAR_FILES}" ] \
    && cp "${JAR_FILES}" /workspace/app.jar

FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app

ENV TZ=Asia/Shanghai
RUN apk add --no-cache tzdata

# Create a non-root system user and group
RUN addgroup -S app && adduser -S -G app -h /app -H app

COPY --from=builder --chown=app:app /workspace/app.jar /app/app.jar

USER app

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
