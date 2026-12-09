# Build from the repository root after `./gradlew <project>:bootJar`:
#   docker build -f services/trust-engine/Dockerfile --build-arg SERVICE_DIR=services/trust-engine .
FROM gcr.io/distroless/java21-debian12:nonroot
ARG SERVICE_DIR
WORKDIR /app
COPY ${SERVICE_DIR}/build/libs/app.jar /app/app.jar
COPY tenants /etc/facepal/tenants
USER nonroot
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
