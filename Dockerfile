# Runtime image for minnows-api. CI builds the app first (./gradlew installDist),
# then copies the result in, so this image needs no Gradle or JDK build tools.
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 minnows
COPY build/install/minnows-api /app
USER 10001
EXPOSE 8080
ENTRYPOINT ["/app/bin/minnows-api"]
