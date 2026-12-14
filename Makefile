# mate-ledger developer commands. Run from WSL2 (see docs/roadmap.md, Evening 0).

# Where the published ports are reachable from, and how host commands see the running stack.
MATE_HOST ?= localhost
STACK_ENV = DATABASE_URL=postgres://mate:mate@$(MATE_HOST):$${MATE_DB_PORT:-5432}/mate_ledger \
	CORE_URL=http://$(MATE_HOST):$${MATE_CORE_PORT:-8080} \
	SINK_URL=http://$(MATE_HOST):$${MATE_SINK_PORT:-8090}
.PHONY: help db-up db-down db-reset psql up down test go-test e2e api-lint verify demo

help: ## Show available targets
	@grep -E '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-10s %s\n", $$1, $$2}'

db-up: ## Start PostgreSQL and wait until it is healthy
	docker compose up -d --wait postgres

db-down: ## Stop PostgreSQL (data kept)
	docker compose stop postgres

db-reset: ## Drop the local database volume and start fresh
	docker compose down -v
	docker compose up -d --wait postgres

psql: ## Open psql in the database container
	docker compose exec postgres psql -U mate -d mate_ledger

up: ## Build and start the whole stack
	docker compose up -d --build --wait

down: ## Stop the whole stack
	docker compose down

test: ## Java tests (Testcontainers, needs Docker) - available from step 1
	cd core && ./mvnw -B verify

go-test: ## Go tests with the race detector - available from step 9
	cd go && go test -race ./...

e2e: up ## Capture a payment in the running stack and expect the webhook at the sink
	cd go && $(STACK_ENV) go test -tags e2e -count=1 -v ./e2e

api-lint: ## Lint the OpenAPI contract
	npx --yes @redocly/cli@2.90.0 lint api/openapi.yaml

verify: api-lint test go-test ## Everything CI runs

demo: up ## Deposit, pay, withdraw and reconcile in the running stack; print balances and breaks
	cd go && $(STACK_ENV) go run ./cmd/demo
