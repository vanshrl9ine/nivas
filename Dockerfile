# syntax=docker/dockerfile:1.7
#
# One Dockerfile for every service:
#   docker build --build-arg SERVICE=listing-service -t nivas/listing-service .
# (docker compose passes SERVICE for each service; see infra/docker-compose.yml)
#
# By default the jar is compiled here from source: only the chosen service and
# the platform modules it needs (-pl ... -am), with the Maven repository on a
# cache mount so ten images do not download the internet ten times.
#
# CI passes JAR_SOURCE=prebuilt instead. Its test job has already built every
# jar against a cached Maven repository; ten image jobs each downloading all
# dependencies from Maven Central at once got rate-limited (HTTP 429).

ARG JAR_SOURCE=source

FROM maven:3.9-eclipse-temurin-21 AS source
ARG SERVICE
WORKDIR /src
COPY pom.xml ./
COPY platform platform
COPY services services
# Downloads can still drop, so the build is retried with backoff: it is safe
# to repeat, and whatever was downloaded before a failure stays in the cache.
# Maven remembers a failed download and will not ask again without -U, which
# made every retry fail instantly on the same missing file.
RUN --mount=type=cache,target=/root/.m2 \
    for attempt in 1 2 3 4; do \
        update=""; [ "$attempt" -gt 1 ] && update="-U"; \
        mvn -q -B -DskipTests $update -pl services/${SERVICE} -am package && break; \
        if [ "$attempt" = 4 ]; then exit 1; fi; \
        echo "Build failed (attempt $attempt); retrying" >&2; sleep $((attempt * 15)); \
    done \
    && cp services/${SERVICE}/target/${SERVICE}-*.jar /app.jar

# A jar built outside Docker, at ci-jars/<service>.jar in the build context.
FROM scratch AS prebuilt
ARG SERVICE
COPY ci-jars/${SERVICE}.jar /app.jar

FROM ${JAR_SOURCE} AS jar

FROM eclipse-temurin:21-jre AS layers
COPY --from=jar /app.jar /app.jar
RUN java -Djarmode=tools -jar /app.jar extract --layers --launcher --destination /layers

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 nivas
WORKDIR /app
# Dependencies change far less often than our code, so they get their own layers.
COPY --from=layers /layers/dependencies/ ./
COPY --from=layers /layers/spring-boot-loader/ ./
COPY --from=layers /layers/snapshot-dependencies/ ./
COPY --from=layers /layers/application/ ./
USER nivas
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
