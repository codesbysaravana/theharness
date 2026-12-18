# The auth service image: docker build -t theharness/auth authentication/
FROM gradle:8.14-jdk21 AS build
# The directory name is the Gradle project name, which names the install directory below.
WORKDIR /authentication
COPY build.gradle .
COPY src ./src
RUN gradle --no-daemon -q installDist

FROM eclipse-temurin:21-jre
# The OpenTelemetry Java agent, pinned to one release and checked against the sha256 that release
# publishes beside the jar (aws-opentelemetry-agent.jar.sha256), so the same commit always builds the
# same image and a swapped jar stops the build instead of shipping.
ADD https://github.com/aws-observability/aws-otel-java-instrumentation/releases/download/v2.33.0/aws-opentelemetry-agent.jar /otel/aws-opentelemetry-agent.jar
RUN echo "c46fbaabf77d87c73e434ae00e671ef12d1f7a8be26bed7c5870fe97aa403292  /otel/aws-opentelemetry-agent.jar" | sha256sum -c -
COPY --from=build /authentication/build/install/authentication /app
EXPOSE 8081
ENTRYPOINT ["/app/bin/authentication"]
