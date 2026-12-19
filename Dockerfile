# The harness service image: docker build -t theharness/app .
# It can drive sandbox containers through the docker CLI (the pod then pairs it with a Docker daemon,
# the dind sidecar in deploy/helm/theharness, reached through DOCKER_HOST) or create one pod per run
# through kubectl, which is why both clients are in the image.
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
# The Kubernetes sandbox backend creates one pod per run and runs the command in it through kubectl,
# so the harness pod needs the client and nothing else: no library, no privileged sidecar, no socket.
# Pinned to one release and checked against the sha256 that release publishes, like the agent below.
ADD https://dl.k8s.io/release/v1.38.0/bin/linux/amd64/kubectl /usr/local/bin/kubectl
RUN echo "1926169e7cc6b4db41157ea544fb523ef2bf610602d2685839e5628fea9c6cdd  /usr/local/bin/kubectl" \
        | sha256sum -c - && chmod 0755 /usr/local/bin/kubectl
# The OpenTelemetry Java agent, pinned to one release and checked against the sha256 that release
# publishes beside the jar (aws-opentelemetry-agent.jar.sha256), so the same commit always builds the
# same image and a swapped jar stops the build instead of shipping.
ADD https://github.com/aws-observability/aws-otel-java-instrumentation/releases/download/v2.33.0/aws-opentelemetry-agent.jar /otel/aws-opentelemetry-agent.jar
RUN echo "c46fbaabf77d87c73e434ae00e671ef12d1f7a8be26bed7c5870fe97aa403292  /otel/aws-opentelemetry-agent.jar" | sha256sum -c -
WORKDIR /app
COPY --from=build /src/target/classes /app/classes
COPY --from=build /src/target/lib /app/lib
COPY sandbox /app/sandbox
ENV SANDBOX_BUILD_DIR=/app/sandbox
EXPOSE 8082 9091
ENTRYPOINT ["java", "-cp", "/app/classes:/app/lib/*", "com.agent.app.App"]
