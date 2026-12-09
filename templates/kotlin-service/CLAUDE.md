# templates/kotlin-service

Purpose: the starting point for every Kotlin service. `make new-service NAME=x LANG=kotlin`
copies it to `services/x`, renames the package and registers it in `settings.gradle.kts`.

Built in: JSON logs with masking (platform/logging/mask.yaml), W3C trace context, RFC 9457
problems, Idempotency-Key on every write, health and readiness probes, Prometheus metrics,
Flyway migration with the outbox table, Helm values (`deploy/values.yaml`).

Commands: `./gradlew :templates:kotlin-service:test`, `:bootRun`.
Red zones: none here; services built from it add their own.
