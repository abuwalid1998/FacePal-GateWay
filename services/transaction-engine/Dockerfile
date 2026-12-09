# Build from the repository root after `./gradlew <project>:bootJar`:
#   docker build -f services/transaction-engine/Dockerfile --build-arg SERVICE_DIR=services/transaction-engine .
FROM gcr.io/distroless/java21-debian12:nonroot
ARG SERVICE_DIR
WORKDIR /app
COPY ${SERVICE_DIR}/build/libs/app.jar /app/app.jar
COPY tenants /etc/facepal/tenants
# Sandbox merchants (creditor accounts) until the merchant API (stage M) is the source.
COPY sim/seed/data/merchants.yaml /etc/facepal/merchants.yaml
USER nonroot
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
