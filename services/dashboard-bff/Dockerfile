# Build from the repository root after `./gradlew :services:dashboard-bff:bootJar`:
#   docker build -f services/dashboard-bff/Dockerfile --build-arg SERVICE_DIR=services/dashboard-bff .
# One image holds the BFF and the dashboard it serves (ADR-0032): the pages are built here from
# web/dashboard with its lockfile, so the signed image is exactly what the browser receives.
FROM node:22-bookworm-slim AS web
WORKDIR /web
COPY web/dashboard/package.json web/dashboard/package-lock.json ./
RUN npm ci --no-audit --no-fund --ignore-scripts
COPY web/dashboard/ ./
RUN npm run build

FROM gcr.io/distroless/java21-debian12:nonroot
ARG SERVICE_DIR
WORKDIR /app
COPY ${SERVICE_DIR}/build/libs/app.jar /app/app.jar
COPY --from=web /web/dist /app/static
ENV DASHBOARD_STATIC_DIR=/app/static
USER nonroot
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
