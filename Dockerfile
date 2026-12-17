# Runtime image for minnows-api. CI builds the app first (./gradlew installDist),
# then copies the result in, so this image needs no Gradle or JDK build tools.
# Docker Hub's official image, pulled through AWS's public mirror: no Docker Hub login or
# rate limits in CI (a Docker Hub auth outage once broke a deploy).
FROM public.ecr.aws/docker/library/eclipse-temurin:21-jre
RUN useradd --system --uid 10001 minnows
COPY build/install/minnows-api /app
USER 10001
EXPOSE 8080
ENTRYPOINT ["/app/bin/minnows-api"]
