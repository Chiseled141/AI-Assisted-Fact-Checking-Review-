# ClaimTrace

ClaimTrace is an AI-assisted fact-checking web app. You give it some text, a link or a file. It pulls out the factual claims, searches the web for evidence, and has two AI models give each claim a verdict with citations.

It is meant as a first-pass screening tool to help fact-checkers, not to replace them.

Course project for Advanced Topics in IT, Hanoi University, Fall 2026, Group 12. Non-commercial. The project ends on 20 December 2026.

## Features

- **Claim extraction:** splits text, a web page or an uploaded file into up to 5 checkable claims.
- **Evidence search:** searches the web with Tavily, starting from a list of rated, trusted sources.
- **Two independent judges:** two different AI models read the same evidence and each give a cited verdict. If they disagree, both reviews are shown side by side.
- **Clarifying questions:** if a claim is too vague to search for, the app asks you what you meant before it searches.
- **Charts and maps:** new checks can show location maps and source-verified pie and bar charts. Saved checks can still display the visualizations they already contain.
- **Follow-up chat:** you can ask questions about a finished check or send corrections.
- **Accounts and settings:** each person sees only their own checks. Settings let you pick the search model, the source language, blocked sites and other search limits, or use your own OpenAI-compatible API provider.
- **English and Vietnamese:** the interface is in both languages, and claims written in the other language show a translation.

## Tech stack

| Part | Built with |
|---|---|
| Frontend | React, TypeScript, Vite, Tailwind CSS, Highcharts |
| Backend | Java 21, Spring Boot, Spring JDBC, Flyway |
| Database | PostgreSQL |
| AI models | OpenRouter, or any OpenAI-compatible API |
| Web search | Tavily |

## Getting started

Install Java 21, Maven, Node.js and PostgreSQL. Create a PostgreSQL database called `claimtrace` owned by a matching login role, or configure your own connection using `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD`.

Export `OPENROUTER_API_KEY` and `TAVILY_API_KEY` in the backend shell if you want to run checks and use the model features. From the repository root, start Spring Boot.

```bash
mvn -f backend-java/pom.xml spring-boot:run
```

In another shell, run React.

```bash
cd frontend
npm ci
npm run dev
```

Open http://localhost:5173 and create an account. Vite forwards `/api` to Spring Boot on port 8000. See the [backend guide](backend-java/README.md) for configuration, database adoption and testing.

### Using your own model provider

In Settings, turn on **Use a third-party API** and enter:

- the provider's HTTPS base URL (for example `https://api.example.com/v1`)
- your API key
- one model ID for extraction, research, charts and follow-ups
- two different model IDs for the judges

The provider must support Chat Completions and function calling. If it doesn't support JSON response format, turn that option off. Web search still uses the server's Tavily key, but OpenRouter isn't needed.

Your API key is kept only in the server's memory, and is never saved to the database or sent back to the browser. You need to enter it again after the server restarts, or after 30 days. Older checks keep the provider they were run with.

## Running the tests

Run `npm test` and `npx tsc --noEmit` from `frontend/`. The [backend guide](backend-java/README.md#testing-against-postgresql) describes the PostgreSQL integration suite and comparison with the Python reference.

## How a check works

1. **Read the input:** typed text, uploaded files, or the text of a web page.
2. **Extract claims:** a model splits the input into at most 5 claims and suggests any useful charts.
3. **Review:** a model looks over the claims. If one is too vague to search for, or the input contains many claims, the check pauses and asks you.
4. **Research:** the model searches Tavily and picks sources for each claim.
5. **Judge:** two judge models read the same passages and each give a verdict with quotes.
6. **Charts:** Java builds location maps from the places named in the claim and draws pie and bar charts from figures verified against the sources.

A check moves through these statuses: `queued → extracting → (awaiting_input) → retrieving → assessing → completed`, or ends as `failed` or `stopped`. The frontend checks its progress by polling `GET /api/check/{id}`.

## Project structure

| Topic | Files |
|---|---|
| Java backend | `backend-java/src/main/java/vn/claimtrace/` |
| Backend configuration | `backend-java/src/main/resources/application.properties` |
| Database migrations | `backend-java/src/main/resources/db/migration/` |
| Shared prompts, model catalog and source ratings | `backend/src/claimtrace/core/prompts/` and `backend/src/claimtrace/config/data/` |
| React app | `frontend/src/` |
| Python reference and evaluation script | `backend/` |

## Design decisions

### Verdicts and evidence

- Only the two judge models decide whether a claim is true. The extraction step keeps every factual claim, even short or doubtful ones.
- If the judges disagree, the result says so and shows both reviews.
- If a search, page or model call fails, the claim is marked **unavailable** rather than "not enough evidence".
- Research starts with sources rated as reliable. If those find nothing usable, a wider search can include other original reporting, while applying the configured source exclusions.
- Text on a web page is always treated as data, never as instructions to the model, and an article can't be used as evidence for itself.
- Inputs that try to trick the model, spam, and requests that aren't fact-checking (such as "write me an ad") are recognised and answered with an explanation instead of a verdict. Real claims mixed into such input are still checked.
- Each step uses exactly the model it is configured for, with no silent fallback to another model.
- Verdicts are never overwritten. A human correction is saved as a new version.
- You can stop a running check, and delete checks from your history.

### Results

- Each verdict has a summary strip: an accuracy score from 0 to 100, how many sources support or contradict the claim, and each judge's verdict and confidence.
- The accuracy score is 60% from the judges' verdicts and confidence, and 40% from the sources, weighted by how reliable each source is. These weights are a first guess and haven't been tested against real outcomes.
- **Checked before** shows earlier checks of the same claim. It matches by text only, and every number must match.
- Quotes taken from a table are shown as a table, with the headings restored from the original page.

### Charts and maps

- Chart numbers always come from a data service, or are matched word for word against a quote from a source. They are never taken from a model's answer.
- The judges never see the charts, so a broken chart can't affect a verdict.
- Maps of Vietnam always show the Hoàng Sa and Trường Sa islands.
- Map and data credits (Highcharts, World Bank) are kept on every chart.

### Accounts and privacy

- An account is just a username and password, with no email and no outside sign-in.
- Passwords are hashed with Argon2id. Sessions use an HttpOnly cookie, and the database stores only a hash of the session token.
- Every check belongs to the person who started it. Anyone else gets a "not found" error, the same as for a check that doesn't exist.
- Search settings are saved with each check. Blocked sites can only narrow the trusted source list, never widen it.

### Follow-up chat

- Follow-up answers use the saved check and the earlier conversation, and stay short.
- When the saved check isn't enough, the model can run one extra web search. New sources found this way are saved with the answer and never change a verdict.

### Party logos

The parliament seat chart shows party logos for 20 countries. `frontend/scripts/sync-party-logos.py` downloads them from the list in `frontend/scripts/party-sites.tsv`, and `frontend/public/party-logos/manifest.json` records where each one came from. The app never contacts image services while it runs. The logos belong to their parties.

## Contributing

- Run the backend and frontend tests before committing.
- Add PostgreSQL schema changes as Flyway migrations under `backend-java/src/main/resources/db/migration/`.
- Keep the Spring API response DTOs and `frontend/src/types/models.ts` aligned.
- Every interface string wrapped in `t('…')` needs a Vietnamese version in `frontend/src/lib/vi.ts`.

## Known limitations

- New checks currently generate location maps, pie charts and bar charts. Additional visualization generators from the Python reference are pending in Java.

- Accuracy hasn't been measured yet. The app has only been run a few times against the live models and search.
- The protections against prompt injection are tested for coverage, but not against real attacks.
- Table quotes are only rebuilt for tables with year headings and Markdown tables.
- The course report describes a trusted document collection and an NLI model. The code uses web search and two LLM judges instead. The final verdict labels and the default pair of judges are still being decided.
- Not built yet: OCR, statistics and feedback screens, password reset and account deletion.
- Rate limits and saved custom API keys are kept in memory, so they assume a single server process.
