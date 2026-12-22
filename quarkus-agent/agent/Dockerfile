# Stage 1: build the Quarkus app. The Maven wrapper downloads Maven, so the image needs only a JDK.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -B -q dependency:go-offline
COPY src src
RUN ./mvnw -B -q package -DskipTests

# Stage 2: run it on a JRE. kagent starts the image with the command set on the Harness
# (see manifests/agent.yaml), so there is no ENTRYPOINT here.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/quarkus-app/ /app/
EXPOSE 80 8081
