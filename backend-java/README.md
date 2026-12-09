# ClaimTrace on Spring Boot

Java 21 and Spring Boot serve the existing React API on port 8000. Spring accepts new checks, queues them in PostgreSQL, and runs the worker. Text, file and URL inputs go through claim extraction, clarification when needed, Tavily evidence lookup, and assessment by two OpenRouter models. Java verifies that each quote occurs in both the passage sent to the judge and the saved source. It then saves the claim, evidence and verdicts together.

Spring also serves check history, check details, saved evidence, verdict revisions, statistics and the controls for reviewing or stopping Java checks. FastAPI on port 8001 handles login and session creation, correction writes, follow-ups and other API routes during migration. Both backends use the same session cookie and database.

Java currently uses server-configured OpenRouter models and Tavily search. The port covers the core assessment flow. Data charts, custom provider credentials and the full Python research workflow are pending.

## Running locally

Start PostgreSQL and run FastAPI from `backend/`. Startup applies the Alembic migrations, including the fields used by the Java worker. See the [main README](../README.md#getting-started) for database setup.

```bash
uv sync --locked
uv run uvicorn claimtrace.main:app --app-dir src --host 127.0.0.1 --port 8001
```

Export `OPENROUTER_API_KEY` and `TAVILY_API_KEY` in the shell where you run Spring. With Java 21 and Maven, start it from the repository root.

```bash
mvn -f backend-java/pom.xml spring-boot:run
```

Use the same PostgreSQL database for both processes. Spring defaults to `jdbc:postgresql://localhost:5432/claimtrace` as user `claimtrace`. Set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD` if FastAPI's `DATABASE_URL` points elsewhere. Export the same `SESSION_COOKIE_NAME` for both processes if you customized it. Use `CLAIMTRACE_FASTAPI_URL` when FastAPI listens on a different port.

Run `npm run dev` from `frontend/` and open http://localhost:5173. Vite forwards `/api` to Spring Boot.

## Testing against PostgreSQL

Use a **disposable PostgreSQL database** because the test fixtures recreate the schema. The pipeline test starts its own Spring process with fake HTTP providers and an unavailable FastAPI upstream. It verifies verdict storage, rejection of unverifiable quotations, review, URL input and stop handling.

From the repository root, build the executable jar with Java 21.

```bash
mvn -f backend-java/pom.xml package
```

Then run the pipeline test from `backend/`.

```bash
TEST_DATABASE_URL=postgresql+psycopg://claimtrace@localhost:5432/claimtrace_contract \
CLAIMTRACE_SPRING_JAR=../backend-java/target/claimtrace-0.1.0-SNAPSHOT.jar \
uv run --locked pytest -q tests/api/test_spring_pipeline.py
```

For the HTTP contract comparison, start both backends against that same disposable database first. The fixture seeds checks through the Python implementation and compares how the two backends read them.

```bash
TEST_DATABASE_URL=postgresql+psycopg://claimtrace@localhost:5432/claimtrace_contract \
CLAIMTRACE_SPRING_URL=http://localhost:8000 \
uv run --locked pytest -q tests/api/test_spring_contract.py
```
