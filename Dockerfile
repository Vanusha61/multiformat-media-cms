FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src src
COPY docker/maven-settings.xml /tmp/maven-settings.xml
RUN --mount=type=cache,target=/root/.m2 mvn -B -s /tmp/maven-settings.xml package -DskipTests
FROM eclipse-temurin:17-jre-alpine
RUN addgroup -S cms && adduser -S cms -G cms
WORKDIR /app
COPY --from=build /app/target/multiformat-media-cms-1.0.0.jar app.jar
USER cms
EXPOSE 8080
ENTRYPOINT ["java","-jar","app.jar"]
