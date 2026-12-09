# ClaimTrace on Spring Boot

Java 21 and Spring Boot serve the API on port 8000, the target of the existing Vite proxy. The Java service reads check history, check details, saved evidence, verdict revisions and usage statistics from PostgreSQL. It accepts the session cookie issued by FastAPI and scopes reads to the signed-in account.

Spring forwards the remaining API routes to FastAPI on port 8001. FastAPI owns schema migrations, authentication, the AI and search pipeline and correction writes during this phase.

## Running locally

With PostgreSQL running, start FastAPI from `backend/` first. Its startup applies the Alembic migrations. See the [main README](../README.md#getting-started) for the database and provider settings.

```bash
uv sync --locked
uv run uvicorn claimtrace.main:app --app-dir src --host 127.0.0.1 --port 8001
```

From the repository root, with Java 21 and Maven installed, start Spring Boot.

```bash
mvn -f backend-java/pom.xml spring-boot:run
```

Use the same PostgreSQL database for both processes. Spring defaults to `jdbc:postgresql://localhost:5432/claimtrace` as user `claimtrace`. Override it with `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD` when FastAPI's `DATABASE_URL` points somewhere else. If you set a custom `SESSION_COOKIE_NAME` for FastAPI, export it for Spring too. Use `CLAIMTRACE_FASTAPI_URL` when FastAPI listens on a different port.

Start React as usual with `npm run dev` from `frontend/`. Open it at http://localhost:5173. The default `/api` proxy sends requests through Spring Boot.

## HTTP contract test

Start both services against the same **disposable PostgreSQL database**. The test recreates the schema, seeds it through FastAPI with fake providers, compares Spring and FastAPI status codes and response bodies, and exercises login and correction through the proxy.

From `backend/`, point `TEST_DATABASE_URL` at that disposable database and run:

```bash
TEST_DATABASE_URL=postgresql+psycopg://claimtrace@localhost:5432/claimtrace_contract \
CLAIMTRACE_SPRING_URL=http://localhost:8000 \
uv run --locked pytest -q tests/api/test_spring_contract.py
```
