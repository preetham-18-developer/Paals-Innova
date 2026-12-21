# Multi-stage Dockerfile for SmartNav v2 core-platform-service (Java 21 / Spring Boot 3)

FROM maven:3.9.9-eclipse-temurin-21 AS builder
WORKDIR /app

COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B test package -DskipTests=false

FROM eclipse-temurin:21-jre-alpine AS runtime
RUN addgroup -S smartnav && adduser -S smartnav -G smartnav
WORKDIR /app

COPY --from=builder /app/target/core-platform-service-*.jar /app/app.jar
RUN chown smartnav:smartnav /app/app.jar
USER smartnav

EXPOSE 8080
ENV JAVA_OPTS="-XX:+UseZGC -XX:MaxRAMPercentage=75.0 -Dfile.encoding=UTF-8"

HEALTHCHECK --interval=10s --timeout=3s --start-period=25s --retries=6 \
    CMD wget -qO- http://localhost:8080/actuator/health/liveness | grep -q UP || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
