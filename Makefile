# FacePal: one command per job, the same for every engineer, agent and CI run (stage B).
SHELL := /bin/bash
.DEFAULT_GOAL := help
GRADLE := ./gradlew --console=plain -q
GO_PKGS := ./...
ENV ?= sandbox
SITE ?= site-b
CELL ?= cell-01
COMPOSE := docker compose -f platform/local/docker-compose.yml

.PHONY: help
help: ## List targets
	@grep -E '^[a-zA-Z0-9_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN{FS=":.*?## "}{printf "  %-18s %s\n", $$1, $$2}'

## ---- everyday --------------------------------------------------------------
.PHONY: test test-kotlin test-go test-contracts test-policies test-load-lib test-evidence test-runbooks test-golive test-pilot test-scripts test-site
test: test-kotlin test-go test-contracts test-policies test-load-lib test-evidence test-runbooks test-golive test-pilot test-scripts test-site ## Unit, contract and policy tests

test-kotlin: ## Kotlin unit and slice tests
	$(GRADLE) test

test-go: ## Go unit tests with the race detector
	go test -race $(GO_PKGS)

test-contracts: ## Contract checks (schemas parse, examples validate)
	./scripts/contracts.sh test

test-load-lib: ## The k6 load tests' phone library (Node 22 test runner; skipped without node)
	@if command -v node >/dev/null 2>&1; then node --test 'tests/load/lib/*.test.js'; else echo "node not found: tests/load/lib skipped"; fi

test-runbooks: ## Every alert has a runbook; promtool checks and unit-tests the rules when installed
	python3 -m pytest -q tests/runbooks

test-golive: ## Go-live pack: checklist owners, status notices, config mounts, Alertmanager routes, production layout
	python3 -m pytest -q tests/golive
	python3 scripts/config-maps.py --check
	python3 scripts/trino-access.py --check

test-pilot: ## Pilot summary and its proposals, rollout policy, tenant readiness (stage Z)
	python3 -m pytest -q tests/pilot

test-evidence: ## The stage W report is current; the approval pack and plans hold together (pip install pyyaml pytest)
	python3 -m pytest -q tests/evidence tests/approvals
	python3 scripts/w-report.py --check

test-scripts: ## The Windows admin and test scripts, run with PowerShell 7 (PWSH; skipped without it; PSSA_MODULE for PSScriptAnalyzer)
	python3 -m pytest -q tests/scripts

test-site: ## The project website in site/: links, facts, privacy; scrolls it in Chromium when Playwright is there (ADR-0065)
	python3 -m pytest -q tests/site

test-policies: ## Rego (opa) and Kyverno policy tests (each skipped when its CLI is absent)
	./scripts/policies.sh test

.PHONY: lint lint-kotlin lint-go lint-contracts
lint: lint-kotlin lint-go lint-contracts ## Formatters and static analysis

lint-kotlin: ## ktlint
	$(GRADLE) ktlintCheck

lint-go: ## gofmt and go vet
	@test -z "$$(gofmt -l .)" || (gofmt -l . ; echo "gofmt needed" ; exit 1)
	go vet $(GO_PKGS)

lint-contracts: ## Spectral lint of the OpenAPI contracts
	./scripts/contracts.sh lint

.PHONY: format
format: ## Apply formatters
	$(GRADLE) ktlintFormat
	gofmt -w $$(git ls-files '*.go')

.PHONY: build
build: ## Build every service artefact
	$(GRADLE) bootJar
	go build $(GO_PKGS)

.PHONY: e2e
e2e: ## End-to-end sandbox payment (milestone 1), services as local processes
	./tests/e2e/run.sh

.PHONY: sdk-android
sdk-android: ## Android SDK and sample bank app: strings check, ktlint, unit and Robolectric tests, Android lint (needs ANDROID_HOME)
	python3 scripts/sdk-strings.py --check
	python3 scripts/app-links.py --check
	cd sdk/android && ./gradlew ktlintCheck test lintDebug :sample-bank-app:assembleDebugAndroidTest

.PHONY: pos
pos: ## POS plug-in: ktlint, core tests, Android lint, app and test terminal (needs ANDROID_HOME)
	cd pos && ./gradlew ktlintCheck test lintDebug :app:assembleDebug :test-terminal:installDist

.PHONY: checkout
checkout: ## checkout.js: types, build check (30 KB, SRI), unit tests, Chromium tests
	cd web/checkout && npm ci --no-audit --no-fund && npm run typecheck && npm run check && npm test && npm run test:browser

.PHONY: dashboard
dashboard: ## Bank dashboard: types, unit and component tests, build, accessibility checks in Chromium
	cd web/dashboard && npm ci --no-audit --no-fund && npm run typecheck && npm test && npm run build && npm run test:browser

.PHONY: facereader
facereader: ## FaceReader: evaluation harness tests, C++ core tests (also under sanitizers)
	cd ml/eval && python3 -m pytest -q
	cd ml/packaging && python3 -m pytest -q test_fr_package.py
	cmake -S sdk/facereader-core/core -B build/facereader -G Ninja -DCMAKE_BUILD_TYPE=RelWithDebInfo && cmake --build build/facereader
	ctest --test-dir build/facereader --output-on-failure
	cmake -S sdk/facereader-core/core -B build/facereader-asan -G Ninja -DFR_SANITIZE=ON && cmake --build build/facereader-asan
	ctest --test-dir build/facereader-asan --output-on-failure

.PHONY: risk-ml
risk-ml: ## Risk model: features, synthetic data, LightGBM training, model server, rollout, Feast and pipeline
	cd ml/risk && python3 -m pytest -q

.PHONY: reports
reports: ## Statements and reports (dbt on DuckDB, fixture events, expected results; pip install -r services/reconciliation/dbt/requirements.txt)
	cd services/reconciliation/dbt && ./test.sh

.PHONY: load-risk load chaos-drill db-drills security w-report
load: ## Payments under load against the local stack with the ledger check (RATE, DURATION; stage W)
	./tests/load/run-payments.sh

chaos-drill: ## The local chaos drill: processes killed under load, then the ledger check (stage W)
	./tests/load/run-chaos.sh

db-drills: ## Local database drills under load: latency per round trip, restore to a mark, failover (stage W)
	./tests/load/run-db-drills.sh

security: ## Probe every local service from outside for the ASVS checks (stage W); evidence in docs/evidence/W/security-local
	./tests/security/run.sh

w-report: ## Rewrite docs/evidence/W-report.md and its charts from docs/evidence/W/ (stage W)
	python3 scripts/w-report.py

load-risk: ## Risk engine k6 latency test against local processes (RATE, DURATION; gate: p95 < 100 ms)
	./tests/load/run-risk.sh

.PHONY: sdk-ios
sdk-ios: ## iOS SDK rules (FacePalCore) and the FaceReader package, on any platform with Swift 5.9+
	swift test --package-path sdk/facereader-core
	swift test --package-path sdk/ios

## ---- local stack (stage D) ---------------------------------------------------
.PHONY: dev dev-check dev-down
dev: ## Start the local stack with simulators (Docker Compose) and load seed data
	$(COMPOSE) up -d --build
	$(COMPOSE) run --rm seed
	./platform/local/dev-check.sh

dev-check: ## Report every local service as green or red
	./platform/local/dev-check.sh

dev-down: ## Stop the local stack and drop its volumes
	$(COMPOSE) down --volumes

## ---- scaffolding (stage H) ---------------------------------------------------
.PHONY: new-service
new-service: ## Create a service from a template: make new-service NAME=x LANG=kotlin|go
	./scripts/new-service.sh "$(NAME)" "$(LANG)"

## ---- environments (stage E, docs/design/techstack.md) -----------------------
.PHONY: site gitops vault cell smoke
site: ## Build a site with Terraform: make site ENV=sandbox SITE=site-b
	./scripts/env.sh site $(ENV) $(SITE)

gitops: ## Hand the cluster to Argo CD
	./scripts/env.sh gitops $(ENV) $(SITE)

vault: ## Start Vault with HSM auto-unseal and load policies
	./scripts/env.sh vault $(ENV) $(SITE)

cell: ## Create a cell from the cell template: make cell CELL=cell-01
	./scripts/env.sh cell $(ENV) $(CELL)

smoke: ## A test payment from a simulated phone to the iBURAQ simulator
	./scripts/env.sh smoke $(ENV) $(CELL)
