# 요리조리 Java 17 MSA 8개 서비스 공용 멀티스테이지 Dockerfile
# 빌드 예시: docker build -f docker/java/Dockerfile --build-arg SERVICE_NAME=identity-service -t yorijori/identity-service:local .

FROM eclipse-temurin:17-jdk AS builder

ARG SERVICE_NAME
WORKDIR /workspace

COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
COPY common ./common
COPY config-server ./config-server
COPY eureka-server ./eureka-server
COPY gateway ./gateway
COPY identity-service ./identity-service
COPY catalog-service ./catalog-service
COPY preference-service ./preference-service
COPY order-service ./order-service
COPY community-service ./community-service

RUN test -n "${SERVICE_NAME}" \
    && chmod +x ./gradlew \
    && ./gradlew ":${SERVICE_NAME}:bootJar" --no-daemon -x test \
    && mkdir -p /out \
    && find "${SERVICE_NAME}/build/libs" -maxdepth 1 -type f -name '*.jar' ! -name '*-plain.jar' -exec cp {} /out/app.jar \; \
    && test -f /out/app.jar

FROM eclipse-temurin:17-jre

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0"

WORKDIR /app

RUN groupadd --system appuser && useradd --system --gid appuser appuser

COPY --from=builder --chown=appuser:appuser /out/app.jar /app/app.jar

USER appuser

ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -jar /app/app.jar"]
