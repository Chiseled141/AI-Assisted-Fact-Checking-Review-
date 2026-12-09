package vn.claimtrace.pipeline;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.api.ApiInput;
import vn.claimtrace.api.ApiProblem;
import vn.claimtrace.api.SessionAuthenticator;
import vn.claimtrace.history.HistoryService;
import vn.claimtrace.history.PassageText;

@Service
class CheckChat {
    private static final String LIMIT = "This check has reached its limit of follow-up questions. Start a new check.";
    private static final String CLEARED = "The follow-up chat was cleared. Please send your question again.";
    private static final String RESULT_MISSING = "That result is no longer available.";
    private static final Map<String, String> CHART_TITLES = Map.ofEntries(
        Map.entry("priceChart", "Price chart"), Map.entry("locationMap", "Places in this claim"),
        Map.entry("incidentMap", "Incident location"), Map.entry("countryMap", "Statistics map"),
        Map.entry("populationPyramid", "Population pyramid"), Map.entry("seatChart", "Seat chart"),
        Map.entry("pieChart", "Share of the total"), Map.entry("barChart", "Bar chart"),
        Map.entry("routeMap", "Route map"), Map.entry("matchResult", "Match result"),
        Map.entry("electionMap", "Election map")
    );

    record Snapshot(String id, long generation, int used, String status, JsonNode provider, JsonNode options) {}
    private record Source(String id, String claim, String title, String publisher, String date, String url, String relation,
                          String excerpt) {}
    private record Focus(String kind, String title, String url, String modelName, String prompt) {}

    private final JdbcClient db;
    private final HistoryService history;
    private final JsonMapper json;
    private final Providers providers;
    private final ChatWrites writes;

    CheckChat(JdbcClient db, HistoryService history, JsonMapper json, Providers providers, ChatWrites writes) {
        this.db = db;
        this.history = history;
        this.json = json;
        this.providers = providers;
        this.writes = writes;
    }

    ObjectNode ask(String user, String id, JsonNode body) {
        String lengthError = "Write a question of at most 1000 characters.";
        String question = ApiInput.text(body.path("question"), Integer.MAX_VALUE, lengthError).strip();
        if (question.isEmpty() || ApiInput.length(question) > 1000) {
            throw ApiInput.invalid(lengthError);
        }
        var files = ApiInput.files(body, json);
        var snapshot = snapshot(user, id);
        if (!"completed".equals(snapshot.status())) {
            throw ApiInput.invalid("Questions open once the check has finished.");
        }
        if (snapshot.used() >= 10) {
            throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, LIMIT);
        }
        var details = history.detail(user, id);
        var storedSources = sources(id);
        var replyId = ApiInput.field(body, "replyToId", "reply_to_id");
        String replyKey = replyId.asString("");
        JsonNode reply = details.path("messages").valueStream().filter(item -> replyKey.equals(item.path("id").asString()))
            .findFirst().orElse(null);
        if (!replyKey.isEmpty() && reply == null) {
            throw ApiInput.invalid("That reply is no longer available.");
        }
        var selected = body.path("target");
        Focus focus = selected.isObject() ? focus(selected, details.path("claims"), storedSources) : answerFocus(reply);

        var access = providers.access(user, snapshot.provider());
        var requested = ApiInput.field(body, "modelId", "model_id");
        var chosen = requested.isString() ? providers.judge(access, requested.asString()) : null;
        if ((!requested.isMissingNode() && !requested.isNull()) && chosen == null) {
            throw ApiInput.invalid("Pick a model from the list.");
        }
        if (!providers.isConfigured(access)) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "The server is missing its API keys, so it can’t answer questions yet.");
        }
        String model = chosen == null ? providers.extractionModel(access) : chosen.model();
        var found = new LinkedHashMap<String, ObjectNode>();
        Providers.Completion completion;
        try {
            completion = providers.complete(access, model, chosen == null || chosen.jsonMode(), "followup",
                context(question, files, details, storedSources, reply, focus), args -> {
                    var passages = json.createArrayNode();
                    for (var page : providers.followupSearch(args, snapshot.options())) {
                        var source = json.createObjectNode().put("url", page.url()).put("title", page.title());
                        found.put(page.url(), source);
                        passages.add(source.deepCopy().put("text", ApiInput.truncate(page.text(), 3000)));
                    }
                    return passages;
                }, 3);
        } catch (ApiProblem problem) {
            throw problem;
        } catch (RuntimeException offline) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "The model could not answer this question. Please try again later.");
        }
        String answer = completion.body().path("answer").asString("").strip();
        if (answer.isEmpty()) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "The model did not return an answer.");
        }
        var citations = json.createArrayNode();
        completion.body().path("source_urls").valueStream().map(JsonNode::asString).distinct()
            .filter(found::containsKey).limit(18).map(found::get).forEach(citations::add);
        var reference = focus == null ? null : json.createObjectNode().put("kind", focus.kind()).put("title", focus.title())
            .put("url", focus.url()).put("modelName", focus.modelName());
        return writes.save(user, snapshot, question, files, answer, completion.model(), citations, reference);
    }

    private Snapshot snapshot(String user, String id) {
        return db.sql("""
            select status, api_provider, search_options, chat_generation,
                cleared_followups + (select count(*) from check_messages where check_id = :id) as used
            from checks where id = :id and user_id = :user
            """).param("id", id).param("user", user)
            .query((row, index) -> new Snapshot(id, row.getLong("chat_generation"), row.getInt("used"), row.getString("status"),
                ApiInput.readNullable(json, row.getString("api_provider")), ApiInput.readNullable(json, row.getString("search_options"))))
            .optional().orElseThrow(ApiProblem::notFound);
    }

    private List<Source> sources(String id) {
        return db.sql("""
            select e.id, e.claim_id, s.title, s.publisher, s.published_at, s.url, e.relation, e.excerpt
            from evidence e join claims c on c.id = e.claim_id join sources s on s.id = e.source_id
            where c.check_id = :check order by c.position, e.position
            """).param("check", id)
            .query((row, index) -> new Source(row.getString("id"), row.getString("claim_id"), row.getString("title"),
                row.getString("publisher"), row.getString("published_at"), row.getString("url"), row.getString("relation"),
                ApiInput.truncate(row.getString("excerpt"), 1500))).list();
    }

    private Focus focus(JsonNode target, JsonNode claims, List<Source> sources) {
        String claimId = ApiInput.field(target, "claimId", "claim_id").asString("");
        String key = target.path("key").asString("");
        String kind = target.path("kind").asString("");
        JsonNode claim = claims.valueStream().filter(item -> item.path("id").asString().equals(claimId)).findFirst()
            .orElseThrow(() -> ApiInput.invalid(RESULT_MISSING));
        return switch (kind) {
            case "source" -> {
                var source = sources.stream().filter(row -> row.claim().equals(claimId) && row.id().equals(key)).findFirst()
                    .orElseThrow(() -> ApiInput.invalid(RESULT_MISSING));
                yield new Focus(kind, source.title(), source.url(), null, input("selected_result", json.valueToTree(source).toString()));
            }
            case "judge" -> {
                var judge = claim.path("current").path("judges").valueStream().filter(item -> item.path("judge").asString().equals(key))
                    .findFirst().orElseThrow(() -> ApiInput.invalid(RESULT_MISSING));
                yield new Focus(kind, key, null, null, input("selected_result", judge.path("review").asString()));
            }
            case "chart" -> {
                if (!CHART_TITLES.containsKey(key) || !(claim.path(key) instanceof ObjectNode chart)) {
                    throw ApiInput.invalid(RESULT_MISSING);
                }
                String label = target.path("label").asString("").strip();
                yield new Focus(kind, label.isEmpty() ? CHART_TITLES.get(key) : ApiInput.truncate(label, 300), null, null,
                    input("selected_result", chartSummary(chart).toString()));
            }
            default -> throw ApiInput.invalid(RESULT_MISSING);
        };
    }

    private ObjectNode chartSummary(ObjectNode chart) {
        var summary = chart.deepCopy();
        for (String key : List.of("prices", "points")) {
            var points = chart.path(key);
            if (points.isArray() && points.size() > 60) {
                var sampled = summary.putArray(key);
                for (int i = 0; i < 60; i++) {
                    sampled.add(points.get((int) Math.rint(i * (points.size() - 1) / 59.0)));
                }
                summary.put(key + "_sampled_from", points.size());
            }
        }
        if (chart.path("values").isObject()) {
            var values = summary.putObject("values");
            values.set("world", chart.path("values").get("world"));
            for (var country : chart.path("selected")) {
                String code = country.path("code").asString();
                values.set(code, chart.path("values").get(code));
            }
        }
        return summary;
    }

    private Focus answerFocus(JsonNode message) {
        if (message == null) {
            return null;
        }
        String title = String.join(" ", PassageText.words(message.path("answer").asString()));
        if (ApiInput.length(title) > 160) {
            title = ApiInput.truncate(title, 157) + "…";
        }
        return new Focus("answer", title, null, message.path("modelName").asString(null), null);
    }

    private String context(String question, JsonNode attachments, JsonNode check, List<Source> sources, JsonNode reply, Focus focus) {
        var prompt = new StringBuilder();
        String original = "url".equals(check.path("inputType").asString())
            ? "A link: " + check.path("inputUrl").asString() + " (" + check.path("title").asString() + ")"
            : check.path("inputText").asString("");
        prompt.append(input("input", ApiInput.truncate(original, 5000)));
        for (var file : check.path("files")) {
            prompt.append(input("attachment", file.path("name").asString() + "\n" + ApiInput.truncate(file.path("text").asString(), 5000)));
        }
        for (var claim : check.path("claims")) {
            var verdict = claim.path("current");
            prompt.append(input("claim", claim.path("text").asString() + "\nVerdict: " + verdict.path("verdict").asString("unavailable")
                + "\nExplanation: " + verdict.path("rationale").asString("") + "\nJudges: " + verdict.path("judges")));
        }
        for (var source : sources) {
            prompt.append(input("passage", source.title() + "\n" + source.publisher() + "\n" + source.date() + "\n" + source.excerpt()));
        }
        var messages = check.path("messages");
        for (int i = Math.max(0, messages.size() - 6); i < messages.size(); i++) {
            var message = messages.get(i);
            if (reply == null || !message.path("id").equals(reply.path("id"))) {
                prompt.append(input("earlier", messageText(message)));
            }
        }
        for (var attachment : attachments) {
            prompt.append(input("attachment", attachment.path("name").asString() + "\n" + ApiInput.truncate(attachment.path("text").asString(), 24_000)));
        }
        if (reply != null) {
            prompt.append(input("reply_to", messageText(reply)));
        }
        if (focus != null && focus.prompt() != null) {
            prompt.append(focus.prompt());
        }
        prompt.append(input("question", question));
        return prompt.toString();
    }

    private static String messageText(JsonNode message) {
        return "Question: " + message.path("question").asString() + "\nAnswer: " + message.path("answer").asString()
            + "\nAdditional sources: " + message.path("sources");
    }

    static String input(String tag, String value) {
        return "<" + tag + ">\n" + value.replace("</" + tag, "< /" + tag) + "\n</" + tag + ">\n\n";
    }

    @Service
    static class ChatWrites {
        private final JdbcClient db;
        private final JsonMapper json;
        private final Providers providers;

        ChatWrites(JdbcClient db, JsonMapper json, Providers providers) {
            this.db = db;
            this.json = json;
            this.providers = providers;
        }

        @Transactional
        ObjectNode save(String user, Snapshot snapshot, String question, JsonNode files, String answer, String model,
                        JsonNode citations, ObjectNode reference) {
            var current = db.sql("""
                select chat_generation, cleared_followups from checks where id = :check and user_id = :user for update
                """).param("check", snapshot.id()).param("user", user)
                .query((row, index) -> Map.entry(row.getLong("chat_generation"), row.getInt("cleared_followups")))
                .optional().orElseThrow(ApiProblem::notFound);
            if (current.getKey() != snapshot.generation()) {
                throw new ApiProblem(HttpStatus.CONFLICT, CLEARED);
            }
            long saved = db.sql("select count(*) from check_messages where check_id = :check").param("check", snapshot.id())
                .query(Long.class).single();
            if (current.getValue() + saved >= 10) {
                throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, LIMIT);
            }
            String id = ApiInput.id("msg");
            var now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
            db.sql("""
                insert into check_messages (id,check_id,question,answer,model,files,sources,reference,created_at)
                values (:id,:check,:question,:answer,:model,cast(:files as json),cast(:sources as json),cast(:reference as json),:now)
                """).param("id", id).param("check", snapshot.id()).param("question", question).param("answer", answer).param("model", model)
                .param("files", files.toString()).param("sources", citations.toString())
                .param("reference", reference == null ? null : reference.toString(), Types.VARCHAR).param("now", now).update();
            var result = json.createObjectNode().put("id", id).put("question", question).put("answer", answer)
                .put("modelName", providers.modelName(model)).put("createdAt", CheckStore.utc(now));
            result.set("files", files);
            result.set("sources", citations);
            result.set("reference", reference);
            return result;
        }
    }
}

@RestController
class CheckChatApi {
    private final CheckChat chat;
    private final SessionAuthenticator auth;

    CheckChatApi(CheckChat chat, SessionAuthenticator auth) {
        this.chat = chat;
        this.auth = auth;
    }

    @PostMapping("/api/check/{id}/messages")
    @ResponseStatus(HttpStatus.CREATED)
    ObjectNode ask(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
        return chat.ask(auth.requireUser(request), id, body);
    }
}
