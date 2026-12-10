# mate-ledger developer commands. Run from WSL2 (see docs/roadmap.md, Evening 0).
.PHONY: help db-up db-down db-reset psql up down test go-test api-lint verify demo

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

up: ## Start the whole stack
	docker compose up -d --wait

down: ## Stop the whole stack
	docker compose down

test: ## Java tests (Testcontainers, needs Docker) - available from step 1
	cd core && ./mvnw -B verify

go-test: ## Go tests with the race detector - available from step 9
	cd go && go test -race ./...

api-lint: ## Lint the OpenAPI contract
	npx --yes @redocly/cli@2.90.0 lint api/openapi.yaml

verify: api-lint test go-test ## Everything CI runs

demo: ## End-to-end demo - available from step 20
	@echo "make demo is implemented in step 20 (see docs/roadmap.md)"; exit 1
