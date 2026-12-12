# syntax=docker/dockerfile:1.7
# Two runtime targets from one build:
#   docker build --target api    -t lisha-api .
#   docker build --target worker -t lisha-media-worker .
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN ./gradlew --no-daemon dependencies > /dev/null
COPY src src
RUN ./gradlew --no-daemon bootJar -x test && java -Djarmode=tools -jar build/libs/*.jar extract --layers --launcher --destination /app

FROM eclipse-temurin:21-jre AS runtime-base
RUN groupadd --system lisha && useradd --system --gid lisha --no-create-home lisha
WORKDIR /app
COPY --from=build /app/dependencies/ ./
COPY --from=build /app/spring-boot-loader/ ./
COPY --from=build /app/snapshot-dependencies/ ./
COPY --from=build /app/application/ ./
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-Djava.io.tmpdir=/tmp", "org.springframework.boot.loader.launch.JarLauncher"]

# API: no media tools installed at all, and the worker is off.
FROM runtime-base AS api
ENV LISHA_MEDIA_WORKER_ENABLED=false
USER lisha

# Media worker: FFmpeg present, API surface disabled, intended to run read-only with a tmpfs /tmp.
FROM runtime-base AS worker
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg && rm -rf /var/lib/apt/lists/*
ENV LISHA_MEDIA_WORKER_ENABLED=true \
    LISHA_SERVE_API=false
USER lisha
