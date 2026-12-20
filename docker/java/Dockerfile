# syntax=docker/dockerfile:1
# Java 모듈 공통 Dockerfile (멀티 스테이지). 로컬 compose(infra/local)와 배포(deploy.yml → ECR)가 같이 쓴다.
#   1단계(build): JDK 이미지에서 Gradle로 jar를 만든다.
#   2단계(run)  : JRE만 있는 가벼운 이미지에 jar만 옮긴다. 소스 · Gradle · JDK는 최종 이미지에 없다.
# 빌드 컨텍스트는 레포 맨 위, 어떤 모듈인지는 MODULE 인자로 받는다. JAVA_VERSION은 infra/local/versions.env 값.
#   docker build -f docker/java/Dockerfile --build-arg JAVA_VERSION=17 --build-arg MODULE=identity-service .
# 무시 목록은 같은 폴더의 Dockerfile.dockerignore (.env가 이미지에 들어가지 않게).

ARG JAVA_VERSION

FROM eclipse-temurin:${JAVA_VERSION}-jdk AS build
ARG MODULE
WORKDIR /src
COPY . .
# --mount=type=cache: Gradle이 받은 라이브러리를 빌드 사이에 재사용 (두 번째부터 빨라짐)
RUN --mount=type=cache,target=/root/.gradle \
    test -n "${MODULE}" \
 && chmod +x ./gradlew \
 && ./gradlew ":${MODULE}:bootJar" --no-daemon -x test \
 && find "${MODULE}/build/libs" -maxdepth 1 -name '*.jar' ! -name '*-plain.jar' -exec cp {} /app.jar \; \
 && test -f /app.jar

FROM eclipse-temurin:${JAVA_VERSION}-jre
# 컨테이너 메모리 한도의 75%까지 힙으로 쓴다 (ECS 태스크 메모리에 맞춰짐)
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0"
# root가 아닌 일반 계정으로 실행
RUN useradd --system --uid 10001 app
USER app
WORKDIR /app
COPY --from=build /app.jar app.jar
ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -jar /app/app.jar"]
