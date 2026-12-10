# Build from the repository root after `./gradlew <project>:bootJar`:
#   docker build -f services/risk-engine/Dockerfile --build-arg SERVICE_DIR=services/risk-engine .
FROM gcr.io/distroless/java21-debian12:nonroot
ARG SERVICE_DIR
WORKDIR /app
COPY ${SERVICE_DIR}/build/libs/app.jar /app/app.jar
# The banks' risk settings and the feature list the model was trained on (ADR-0023).
COPY tenants /etc/facepal/tenants
COPY ml/features/features.yaml /etc/facepal/risk/features.yaml
USER nonroot
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
