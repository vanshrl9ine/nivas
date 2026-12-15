# syntax=docker/dockerfile:1.7
#
# One Dockerfile for every service:
#   docker build --build-arg SERVICE=listing-service -t nivas/listing-service .
# (docker compose passes SERVICE for each service; see infra/docker-compose.yml)
#
# The build stage compiles only the chosen service and the platform modules it
# needs (-pl ... -am), with the Maven repository on a cache mount so ten images
# do not download the internet ten times.

FROM eclipse-temurin:21-jdk AS build
ARG SERVICE
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY platform platform
COPY services services
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -q -B -DskipTests -pl services/${SERVICE} -am package \
    && cp services/${SERVICE}/target/${SERVICE}-*.jar /app.jar \
    && java -Djarmode=tools -jar /app.jar extract --layers --launcher --destination /layers

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 nivas
WORKDIR /app
# Dependencies change far less often than our code, so they get their own layers.
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
USER nivas
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
