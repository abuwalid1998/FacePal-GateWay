# ADR-0002: Kotlin for payment services, Go for edge, connector and simulators

- Status: accepted
- Date: 2026-12-09
- Deciders: solution architect, backend lead
- Stage: A

## Context
docs/design/techstack.md chooses Kotlin on the JVM (Spring Boot) for payment services, Go for
the edge and connector, Python for ML. Payment logic needs strong typing for money and a mature
ecosystem for JOSE (Nimbus), PKCS#11 and Resilience4j; the edge and connector need small, fast
single binaries that banks can install.

## Options considered
1. One language everywhere (Kotlin or Go): fewer toolchains; either weak at the edge (JVM start-up,
   image size) or thinner money and JOSE libraries.
2. Kotlin + Go + Python as in the tech stack.

## Decision
Kotlin 2 on JDK 21 with Spring Boot 3 for services 08–13 and 16; Go for 07 (edge plug-ins and
cell router), 14 (notifications), 23 (bank connector) and the simulators in `sim/`; Python for ML.
Kotlin builds with one Gradle multi-project at the root; Go with one module at the root (`go.mod`).

## Consequences
Two service templates (stage H) and two lint/test toolchains in CI. Money in Kotlin is
`BigDecimal` behind a `Money` value type; in Go it is a decimal string parsed to integer minor
units, never `float64`.
