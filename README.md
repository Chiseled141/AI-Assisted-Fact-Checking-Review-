# ClaimTrace

ClaimTrace is an AI-assisted fact-checking app for reviewing text, links, and files. It extracts checkable claims, finds source passages, and saves two model assessments with citations so a reader can inspect and correct the result.

Individually designed and implemented for Advanced Topics in IT at Hanoi University, Fall 2026 (Group 12).

## How it works

1. Submit text, a public URL, or a plain-text file. ClaimTrace extracts up to five claims and asks for clarification when needed.
2. Tavily searches for evidence, starting with rated sources and applying the reader's search settings.
3. Two OpenRouter models assess the same passages. The backend checks each quotation against the passage and the saved source. The result keeps both assessments when the models disagree.
4. PostgreSQL stores the result, evidence, and revision history. A correction adds a new revision. If two requests try to correct the same version, one saves and the other receives a conflict.
5. From a saved check, the reader can inspect citations, ask a follow-up question, or find similar checks in their own history.

The React interface supports English and Vietnamese. It shows check progress, saved evidence and charts, and follow-up messages.

| Layer | Stack |
| --- | --- |
| Frontend | React, TypeScript, Vite, Tailwind CSS, Highcharts, MapLibre |
| Backend | Java 21, Spring Boot, Spring JDBC |
| Storage | PostgreSQL, Flyway |
| Providers | OpenRouter, Tavily, configurable OpenAI-compatible model endpoint |

## Run locally

Install Java 21, Maven, Node.js with npm, and PostgreSQL. With PostgreSQL running, create the local role and database if they do not already exist.

```bash
createuser -P claimtrace
createdb --owner=claimtrace claimtrace
```

Set `SPRING_DATASOURCE_PASSWORD` to the role's password. Spring defaults to `jdbc:postgresql://localhost:5432/claimtrace` as user `claimtrace`. Override the URL and user with `SPRING_DATASOURCE_URL` and `SPRING_DATASOURCE_USERNAME` when using a different database.

Export `OPENROUTER_API_KEY` and `TAVILY_API_KEY` to run new checks with the default providers. Start the Spring Boot API from the repository root.

```bash
mvn -f backend-java/pom.xml spring-boot:run
```

In a second terminal, start the React dev server.

```bash
cd frontend
npm ci
npm run dev
```

Open [ClaimTrace on localhost](http://localhost:5173) and create an account. Vite sends `/api` requests to Spring Boot on port `8000`. Spring handles accounts, checks, follow-ups, and corrections.

### Custom model provider

Open **Settings → Use a third-party API** and enter a public HTTPS base URL, API key, a model for extraction and research, and two distinct judge models. The provider needs Chat Completions and function calling. Turn off JSON mode in Settings if the provider requires plain text responses. Tavily still uses the server's search key.

Custom model keys live in the Spring process for up to 30 days and need to be entered again after restart. Each saved check keeps its provider settings.

## Testing and existing data

Run the frontend checks from `frontend/`.

```bash
npm test
npm run typecheck
npm run build
```

The backend integration tests use PostgreSQL and simulated provider responses. Flyway creates a fresh database schema and can adopt the supported PostgreSQL schema from the Python version. The backend guide has the test commands and the steps for using an existing database. [Spring Boot setup and verification](backend-java/README.md)

## Current scope

- The Java pipeline generates location maps and source-verified pie and bar charts. React can also display historical charts saved by the Python version. Java generators for other chart types are pending.
- Quote checks establish that a quotation appears in the saved source. Verdict quality on a labeled real-world dataset is still unmeasured.

## Repository layout

| Path | Purpose |
| --- | --- |
| `frontend/` | React pages, API client, charts, and frontend tests |
| `backend-java/` | Spring Boot API, check worker, and Flyway migrations |
| `backend/` | Shared prompt and configuration files, Python evaluation tools, and compatibility fixtures |

Party logo sources for historical seat charts are recorded in the [logo manifest](frontend/public/party-logos/manifest.json).
