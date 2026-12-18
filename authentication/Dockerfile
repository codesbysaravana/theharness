# The auth service image: docker build -t theharness/auth authentication/
FROM gradle:8.14-jdk21 AS build
# The directory name is the Gradle project name, which names the install directory below.
WORKDIR /authentication
COPY build.gradle .
COPY src ./src
RUN gradle --no-daemon -q installDist

FROM eclipse-temurin:21-jre
ADD https://github.com/aws-observability/aws-otel-java-instrumentation/releases/latest/download/aws-opentelemetry-agent.jar /otel/aws-opentelemetry-agent.jar
COPY --from=build /authentication/build/install/authentication /app
EXPOSE 8081
ENTRYPOINT ["/app/bin/authentication"]
