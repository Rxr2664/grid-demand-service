FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN sh ./gradlew --no-daemon dependencies > /dev/null
COPY src src
RUN sh ./gradlew --no-daemon installDist

FROM eclipse-temurin:21-jre
RUN useradd --system app
COPY --from=build /src/build/install/grid-demand-service /app
USER app
EXPOSE 8080
ENTRYPOINT ["/app/bin/grid-demand-service"]
CMD ["serve"]
