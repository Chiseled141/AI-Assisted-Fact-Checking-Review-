# ClaimTrace on Spring Boot

Java 21 and Spring Boot serve all of the React API on port 8000. Spring manages user sessions, runs checks, answers follow-up questions and publishes corrections using PostgreSQL. Flyway creates the schema on an empty database and adopts an existing ClaimTrace PostgreSQL database at the Alembic schema shipped with the FastAPI branch.

## Run locally

Create a PostgreSQL database and login role. Spring defaults to database `claimtrace` at `jdbc:postgresql://localhost:5432/claimtrace` with username `claimtrace`. Set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD` for a different connection.

Export `OPENROUTER_API_KEY` and `TAVILY_API_KEY` in the shell running Spring. Custom model credentials can be entered in Settings after signing in. The endpoint must offer public HTTPS, Chat Completions and function calling. The per-account key is kept in the Java process for up to 30 days. The database holds only its endpoint and model settings.

Start the backend from the repository root with Java 21 and Maven.

```bash
mvn -f backend-java/pom.xml spring-boot:run
```

Run `npm ci` followed by `npm run dev` in `frontend/`. Open http://localhost:5173. The existing Vite proxy routes `/api` to Spring Boot.

Use `SESSION_COOKIE_NAME` to match a custom cookie name on an existing database. Set `SESSION_COOKIE_SECURE=true` when serving the API over HTTPS. The server binds to loopback by default.

## Existing data

Flyway preserves existing users, Argon2id hashes, active sessions, checks, judgments, messages, and saved charts. It adopts the latest Python schema and records its own migration history. Plan the cutover with the Python service stopped so the Java API owns check and correction writes. Interrupted Python checks are marked failed. Checks saved while awaiting input can resume in Java.

Java currently creates location maps and verified pie and bar charts. New price, country statistics, election, seat, population, route, incident, and match visualizations still need their Java implementations. The Python reference remains available for the evaluation script and compatibility tests.

## Testing against PostgreSQL

The tests start Spring Boot with fake HTTP providers. The standalone suite covers accounts, retrieval and assessment, exact-quote validation, follow-up citations, and parallel corrections. The compatibility suite rebuilds the older schema with its Python fixture and verifies that Spring adopts and reads it.

Build the jar from the repository root.

```bash
mvn -f backend-java/pom.xml clean package
```

Create a **disposable PostgreSQL database** and run the tests from `backend/`.

```bash
TEST_DATABASE_URL=postgresql+psycopg://claimtrace@localhost:5432/claimtrace_contract \
CLAIMTRACE_SPRING_JAR=../backend-java/target/claimtrace-0.1.0-SNAPSHOT.jar \
uv run --locked pytest -q tests/api/test_spring_pipeline.py tests/api/test_spring_contract.py
```
