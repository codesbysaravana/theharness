# The harness service image: docker build -t theharness/app .
# It drives sandbox containers through the docker CLI, so the pod pairs it with a Docker daemon
# (the dind sidecar in deploy/helm/theharness) reached through DOCKER_HOST.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests compile dependency:copy-dependencies \
        -DincludeScope=runtime -DoutputDirectory=target/lib

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends git ca-certificates \
    && rm -rf /var/lib/apt/lists/*
COPY --from=docker:27-cli /usr/local/bin/docker /usr/local/bin/docker
ADD https://github.com/aws-observability/aws-otel-java-instrumentation/releases/latest/download/aws-opentelemetry-agent.jar /otel/aws-opentelemetry-agent.jar
WORKDIR /app
COPY --from=build /src/target/classes /app/classes
COPY --from=build /src/target/lib /app/lib
COPY sandbox /app/sandbox
ENV SANDBOX_BUILD_DIR=/app/sandbox
EXPOSE 8082 9091
ENTRYPOINT ["java", "-cp", "/app/classes:/app/lib/*", "com.agent.app.App"]
