# Build from the repository root after `./gradlew <project>:bootJar`:
#   docker build -f services/merchant-api/Dockerfile --build-arg SERVICE_DIR=services/merchant-api .
FROM gcr.io/distroless/java21-debian12:nonroot
ARG SERVICE_DIR
WORKDIR /app
COPY ${SERVICE_DIR}/build/libs/app.jar /app/app.jar
COPY tenants /etc/facepal/tenants
# Sandbox merchants, seeded at start (SEED_MERCHANTS_FILE); production merchants come from onboarding.
COPY sim/seed/data/merchants.yaml /etc/facepal/merchants.yaml
USER nonroot
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
