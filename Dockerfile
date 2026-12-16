# javahook: one Java jar + Postgres (see docker-compose.yml)
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline || true
COPY src ./src
RUN mvn -B -q package -DskipTests

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S javahook && adduser -S javahook -G javahook
WORKDIR /app
COPY --from=build /build/target/javahook.jar /app/javahook.jar
USER javahook
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/javahook.jar"]
