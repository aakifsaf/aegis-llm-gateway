# Stage 1: Build executable JAR
FROM maven:3.9.6-eclipse-temurin-21 AS builder
WORKDIR /build
COPY pom.xml .
RUN mvn dependency:go-offline -B
COPY src ./src
RUN mvn package -DskipTests -B

# Stage 2: Lightweight non-root runtime
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S aegis && adduser -S aegis -G aegis
COPY --from=builder /build/target/*.jar app.jar
RUN chown aegis:aegis app.jar
USER aegis
EXPOSE 8080 8081
ENTRYPOINT ["java", "-jar", "app.jar"]
