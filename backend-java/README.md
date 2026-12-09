# ClaimTrace backend

The Spring Boot service runs on Java 21 and serves the React API at `http://127.0.0.1:8000` by default. Vite forwards `/api` requests to it. [Local setup in the project README](../README.md#run-locally)

## Configuration

| Environment variable | Purpose |
| --- | --- |
| `SPRING_DATASOURCE_URL` | PostgreSQL connection. Defaults to `jdbc:postgresql://localhost:5432/claimtrace`. |
| `SPRING_DATASOURCE_USERNAME` | PostgreSQL role. Defaults to `claimtrace`. |
| `SPRING_DATASOURCE_PASSWORD` | Password for the configured PostgreSQL role. |
| `OPENROUTER_API_KEY` | Enables the default model provider. |
| `TAVILY_API_KEY` | Enables web search and webpage extraction. |
| `SESSION_COOKIE_NAME` | Cookie name. Defaults to `claimtrace_session`. |
| `SESSION_COOKIE_SECURE` | Set to `true` when serving the API over HTTPS. |

Custom model keys are held in memory. PostgreSQL stores endpoint and model settings, password hashes, hashed session tokens, and check data.

## Existing PostgreSQL data

To move an existing ClaimTrace database from the Python version, stop the Python server and point Spring Boot at the database. Flyway adopts the PostgreSQL schema shipped with the FastAPI branch and applies the Java migrations. Existing accounts, sessions, check results, corrections, messages, and chart data remain readable. Checks interrupted during a run are marked failed. Checks waiting for a clarification can resume in Java.

The Java service generates location maps and verified pie and bar charts for new checks. Java generators for price, country statistics, election, seat, population, route, incident, and match visualizations are pending.

## Testing against PostgreSQL

Build the executable JAR from the repository root.

```bash
mvn -f backend-java/pom.xml clean package
```

Create a **disposable PostgreSQL test database**. The compatibility fixture recreates its schema. Then run the integration suite from `backend/` with uv installed.

```bash
TEST_DATABASE_URL=postgresql+psycopg://claimtrace@localhost:5432/claimtrace_contract \
CLAIMTRACE_SPRING_JAR=../backend-java/target/claimtrace-0.1.0-SNAPSHOT.jar \
uv run --locked pytest -q tests/api/test_spring_pipeline.py tests/api/test_spring_contract.py
```

The tests launch Spring Boot with simulated HTTP providers. They cover the standalone pipeline, account sessions, quote verification, follow-ups, concurrent corrections, and compatibility with saved Python data. The Python evaluation script in `backend/src/claimtrace/core/evaluate.py` remains available for experiments with labeled data.
