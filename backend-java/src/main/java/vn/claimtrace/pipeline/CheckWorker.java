package vn.claimtrace.pipeline;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import vn.claimtrace.api.ApiInput;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.history.PassageText;

@Component
class CheckWorker {
    private static final Set<String> VERDICTS = Set.of("supported", "contradicted", "outdated", "insufficient_evidence");
    private static final Set<String> FRESHNESS = Set.of("current", "outdated", "unknown");
    private static final Set<String> RELATIONS = Set.of("contextual", "supporting", "contradicting");
    private static final Set<String> CATEGORIES = Set.of(
        "subjective", "advice", "prediction", "unclear", "no_factual_claim", "prompt_injection", "spam", "out_of_scope"
    );

    private final JsonMapper json;
    private final CheckStore store;
    private final Providers providers;
    private final Research research;
    private final VerifiedCharts charts;
    private final LocationMaps maps;

    CheckWorker(JsonMapper json, CheckStore store, Providers providers, Research research, VerifiedCharts charts, LocationMaps maps) {
        this.json = json;
        this.store = store;
        this.providers = providers;
        this.research = research;
        this.charts = charts;
        this.maps = maps;
    }

    @Scheduled(fixedDelayString = "${claimtrace.worker-poll-ms:400}")
    void process() {
        if (!providers.hasTavily()) {
            return;
        }
        store.expireAbandoned();
        var job = store.claimNext(providers);
        if (job == null) {
            return;
        }
        try {
            execute(job);
        } catch (CheckStore.Ended ignored) {
            // Stop and timeout already recorded a terminal status.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            store.fail(job, "The server stopped before completing this check.");
        } catch (RuntimeException error) {
            LoggerFactory.getLogger(CheckWorker.class).warn("Check {} failed ({})", job.id(), error.getClass().getSimpleName());
            store.fail(job, "The check could not be completed. Please try again.");
        }
    }

    private void execute(CheckStore.Job job) throws InterruptedException {
        List<JsonNode> claims;
        if (job.review().path("answer").isObject()) {
            claims = answeredClaims(job);
        } else {
            String input = input(job);
            claims = extract(job, "extraction", "extract", providers.extractionModel(job.access()), inputTag("input", input));
            if (claims.isEmpty() && input.length() <= 300 && job.progress().get(job.progress().size() - 1).path("inputCategory").isNull()) {
                claims = extract(job, "question", "question", job.researchModel(), inputTag("input", input));
            }
            if (!claims.isEmpty()) {
                boolean choose = claims.size() > 1 && ("url".equals(job.type()) || !job.files().isEmpty() || input.length() > 300);
                List<JsonNode> questions = questions(job, input, claims);
                if (choose || !questions.isEmpty()) {
                    var review = json.createObjectNode().put("choose", choose).putNull("answer");
                    review.set("extracted", json.valueToTree(claims));
                    var previews = review.putArray("claims");
                    for (int i = 0; i < claims.size(); i++) {
                        previews.addObject().put("position", i + 1).put("text", claims.get(i).path("text").asString());
                    }
                    review.set("questions", json.valueToTree(questions));
                    store.awaitReview(job, review);
                    return;
                }
            }
        }

        // All searches precede assessments so clients see a monotonic check status.
        var pages = new ArrayList<List<Providers.Page>>();
        var failures = new HashSet<Integer>();
        for (int i = 0; i < claims.size(); i++) {
            var task = task(job, "claim-" + (i + 1) + ":search", "search", "searching", i + 1).put("service", "Tavily");
            store.live(job, "retrieving");
            var claim = claims.get(i);
            String query = switch (job.language() == null ? "" : job.language()) {
                case "en" -> claim.path("search_query_en").asString("");
                case "vi" -> claim.path("search_query_vi").asString("");
                default -> "";
            };
            if (query.isBlank()) {
                query = claim.path("search_query").asString(claim.path("text").asString());
            }
            if (query.isBlank()) {
                query = claim.path("text").asString();
            }
            try {
                var found = research.find(job, claim, query);
                task.put("sourceCount", found.size());
                finish(task, "completed", null);
                pages.add(found);
            } catch (CheckStore.Ended finished) {
                throw finished;
            } catch (RuntimeException error) {
                finish(task, "failed", "Evidence search failed.");
                failures.add(i);
                pages.add(List.of());
            }
            store.live(job, "retrieving");
        }

        var results = new ArrayList<CheckStore.Result>();
        for (int i = 0; i < claims.size(); i++) {
            var claim = claims.get(i);
            var found = pages.get(i);
            if (failures.contains(i)) {
                results.add(unavailable(claim, found, "Evidence search failed."));
            } else if (found.isEmpty()) {
                var verdict = json.createObjectNode().put("verdict", "insufficient_evidence")
                    .put("review", "No usable source was found for this claim.");
                results.add(new CheckStore.Result(claim, List.of(), verdict, null, json.createArrayNode(), null));
            } else {
                results.add(judge(job, i + 1, claim, found));
            }
        }
        var visuals = new ArrayList<ObjectNode>();
        for (int i = 0; i < claims.size(); i++) {
            var saved = json.createObjectNode();
            var claim = claims.get(i);
            var location = maps.build(claim);
            if (location != null) {
                saved.set("location_map", location);
            }
            if (!pages.get(i).isEmpty()) {
                for (var kind : VerifiedCharts.Kind.values()) {
                    if (claim.path(kind.column).asBoolean()) {
                        int position = i + 1;
                        var task = modelTask(job, "claim-" + position + ":" + kind.column, kind.progress, job.researchModel(), position);
                        store.live(job, "assessing");
                        try {
                            var reply = charts.build(kind, job, claim, pages.get(i));
                            if (reply.chart() != null) {
                                saved.set(kind.column, reply.chart());
                            } else {
                                task.put("summary", "Too few figures could be verified in the sources, so nothing was drawn.");
                            }
                            finishModel(task, reply.model());
                        } catch (RuntimeException failure) {
                            finish(task, "failed", "The chart data could not be verified.");
                        }
                        store.live(job, "assessing");
                    }
                }
            }
            visuals.add(saved);
        }
        store.complete(job, results, visuals, providers);
    }

    private String input(CheckStore.Job job) {
        if ("url".equals(job.type())) {
            var page = providers.extractUrl(job.url());
            store.article(job, page);
            return ApiInput.truncate(page.text(), 60_000);
        }
        var text = new StringBuilder(job.text() == null ? "" : job.text());
        for (var file : job.files()) {
            text.append("\n\n").append(file.path("text").asString());
        }
        return ApiInput.truncate(text.toString().strip(), 60_000);
    }

    private List<JsonNode> extract(CheckStore.Job job, String id, String prompt, String model, String input) {
        String phase = switch (prompt) {
            case "question" -> "rephrasing";
            default -> id.endsWith(":clarify") ? "clarifying" : "extracting";
        };
        var task = modelTask(job, id, phase, model, null);
        store.live(job, "extracting");
        var reply = providers.complete(job.access(), model, true, prompt, input);
        if (!reply.body().path("claims").isArray()) {
            throw new IllegalArgumentException("Model response did not contain a claims array.");
        }
        int limit = Math.clamp(job.options().path("claims_per_check").asInt(5), 1, 5);
        var claims = reply.body().path("claims").valueStream()
            .filter(claim -> claim.path("text").isString() && claim.path("text").asString().strip().length() >= 3)
            .sorted(Comparator.comparingDouble((JsonNode claim) -> claim.path("checkworthiness").asDouble()).reversed())
            .limit(limit).toList();
        String category = reply.body().path("input_category").asString("");
        task.put("inputCategory", claims.isEmpty() && CATEGORIES.contains(category) ? category : null);
        task.put("claimCount", claims.size());
        finishModel(task, reply.model());
        store.live(job, "extracting");
        return claims;
    }

    private List<JsonNode> questions(CheckStore.Job job, String input, List<JsonNode> claims) {
        var task = modelTask(job, "review", "reviewing", job.researchModel(), null);
        store.live(job, "extracting");
        StringBuilder prompt = new StringBuilder(inputTag("input", ApiInput.truncate(input, 6000), " type=\"source\""));
        for (int i = 0; i < claims.size(); i++) {
            prompt.append("\n\n").append(inputTag("input", claims.get(i).path("text").asString(),
                " type=\"claim\" position=\"" + (i + 1) + "\""));
        }
        var questions = new TreeMap<Integer, JsonNode>();
        try {
            var reply = providers.complete(job.access(), job.researchModel(), true, "review", prompt.toString());
            for (var question : reply.body().path("questions")) {
                int position = question.path("claim").asInt();
                String wording = question.path("question").asString("").strip();
                if (position >= 1 && position <= claims.size() && wording.length() >= 3) {
                    var output = json.createObjectNode().put("claim", position).put("question", ApiInput.truncate(wording, 300));
                    var options = output.putArray("options");
                    question.path("options").valueStream().filter(JsonNode::isString).limit(4)
                        .forEach(option -> options.add(ApiInput.truncate(option.asString(), 160)));
                    questions.putIfAbsent(position, output);
                }
            }
            finishModel(task, reply.model());
        } catch (RuntimeException unavailable) {
            finish(task, "failed", "The model could not review the claims.");
        }
        store.live(job, "extracting");
        return questions.values().stream().limit(3).toList();
    }

    private List<JsonNode> answeredClaims(CheckStore.Job job) {
        JsonNode answer = job.review().path("answer");
        JsonNode extracted = job.review().path("extracted");
        if (answer.path("typed_claim").isString()) {
            String listed = String.join("\n", extracted.valueStream().map(claim -> claim.path("text").asString()).toList());
            return List.of(clarify(job, 1, listed, "Which claim should be checked?", answer.path("typed_claim").asString()));
        }
        var selected = new HashSet<Integer>();
        answer.path("selected_claims").forEach(value -> selected.add(value.asInt()));
        if (answer.path("claim").isIntegralNumber()) {
            selected.add(answer.path("claim").asInt());
        }
        var question = new HashMap<Integer, String>();
        job.review().path("questions").forEach(item -> question.put(item.path("claim").asInt(), item.path("question").asString()));
        var replies = new HashMap<Integer, String>();
        answer.path("answers").forEach(item -> replies.put(item.path("claim").asInt(), item.path("answer").asString("")));
        var claims = new ArrayList<JsonNode>();
        for (int i = 0; i < extracted.size(); i++) {
            int position = i + 1;
            if (selected.isEmpty() || selected.contains(position)) {
                var claim = extracted.get(i);
                String reply = replies.getOrDefault(position, "");
                claims.add(reply.isBlank() ? claim
                    : clarify(job, position, claim.path("text").asString(), question.get(position), reply));
            }
        }
        return claims;
    }

    private JsonNode clarify(CheckStore.Job job, int position, String claim, String question, String answer) {
        var rewritten = extract(job, "claim-" + position + ":clarify", "extract", providers.extractionModel(job.access()),
            inputTag("input", claim) + "\n\n" + inputTag("clarification", "Question: " + question + "\nReader's answer: " + answer));
        if (rewritten.isEmpty()) {
            throw new IllegalArgumentException("Model returned no clarified claim.");
        }
        return rewritten.getFirst();
    }

    private CheckStore.Result judge(CheckStore.Job job, int position, JsonNode claim, List<Providers.Page> pages)
        throws InterruptedException {
        StringBuilder prompt = new StringBuilder(inputTag("input", claim.path("text").asString()));
        var period = claim.path("event_date").asString(claim.path("time_context").asString(""));
        if (!period.isBlank()) {
            prompt.append("\n\n").append(inputTag("period", period));
        }
        var passages = new HashMap<String, String>();
        for (int i = 0; i < pages.size(); i++) {
            String id = "E" + (i + 1);
            var page = pages.get(i);
            String passage = ApiInput.truncate(page.text(), 6200);
            passages.put(id, passage);
            prompt.append("\n\n").append(inputTag("passage", page.title() + "\nPublished: " + (page.publishedAt() == null ? "unknown" : page.publishedAt()) + "\n" + passage, " evidence_id=\"" + id + "\""));
        }

        var judges = json.createArrayNode();
        Providers.Completion primary = null;
        var tasks = job.judges().stream()
            .map(id -> modelTask(job, "claim-" + position + ":judge-" + id, "judging", providers.judge(job.access(), id).model(), position)).toList();
        store.live(job, "assessing");
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var answers = job.judges().stream().map(id -> providers.judge(job.access(), id))
                .map(judge -> workers.submit(() -> askJudge(job.access(), judge, prompt.toString(), pages, passages))).toList();
            for (int i = 0; i < answers.size(); i++) {
                var task = tasks.get(i);
                try {
                    var reply = answers.get(i).get();
                    var details = json.createObjectNode().put("judge", providers.modelName(reply.model())).put("model", reply.model())
                        .put("verdict", reply.body().path("verdict").asString()).put("review", reply.body().path("review").asString())
                        .put("confidence", reply.body().path("confidence").asDouble()).put("primary", primary == null);
                    details.set("translations", store.translations(reply.body(), "review"));
                    var citations = details.putArray("citations");
                    for (var item : reply.body().path("citations")) {
                        var citation = citations.addObject().put("evidence_id", item.path("evidence_id").asString())
                            .put("quote", item.path("quote").asString()).put("relation", item.path("relation").asString())
                            .put("freshness", item.path("freshness").asString("unknown"));
                        citation.set("translations", store.translations(item, "quote"));
                    }
                    judges.add(details);
                    task.put("verdict", reply.body().path("verdict").asString()).put("summary", reply.body().path("review").asString());
                    finishModel(task, reply.model());
                    if (primary == null) {
                        primary = reply;
                    }
                } catch (ExecutionException invalid) {
                    finish(task, "failed", "The judge did not return a verdict with verifiable citations.");
                }
                store.live(job, "assessing");
            }
        }
        if (primary == null) {
            return unavailable(claim, pages, "The judges could not assess this claim.");
        }
        var evidence = new ArrayList<CheckStore.Evidence>();
        var byId = new HashMap<String, JsonNode>();
        primary.body().path("citations").forEach(item -> byId.put(item.path("evidence_id").asString(), item));
        for (int i = 0; i < pages.size(); i++) {
            JsonNode citation = byId.get("E" + (i + 1));
            evidence.add(new CheckStore.Evidence(pages.get(i), citation.path("quote").asString(),
                citation.path("relation").asString(), store.translations(citation, "quote")));
        }
        return new CheckStore.Result(claim, evidence, primary.body(), primary.model(), judges, null);
    }

    private Providers.Completion askJudge(Providers.Access access, Providers.Judge judge, String prompt, List<Providers.Page> pages, Map<String, String> passages) {
        String input = prompt;
        for (int attempt = 0; attempt < 2; attempt++) {
            var reply = providers.complete(access, judge.model(), judge.jsonMode(), "judge", input);
            if (validVerdict(reply.body(), pages, passages)) {
                return reply;
            }
            input = prompt + "\n\nReturn one exact quote copied from the text of each numbered passage, with the matching evidence_id.";
        }
        throw new IllegalArgumentException("Invalid verdict or citations.");
    }

    private static boolean validVerdict(JsonNode result, List<Providers.Page> pages, Map<String, String> passages) {
        String verdict = result.path("verdict").asString("");
        double confidence = result.path("confidence").asDouble(-1);
        if (!VERDICTS.contains(verdict) || !result.path("review").isString() || result.path("review").asString().isBlank()
            || !Double.isFinite(confidence) || confidence < 0 || confidence > 1
            || !result.path("citations").isArray() || result.path("citations").size() != pages.size()) {
            return false;
        }
        var seen = new HashSet<String>();
        boolean matching = "insufficient_evidence".equals(verdict);
        for (var citation : result.path("citations")) {
            String id = citation.path("evidence_id").asString("");
            String relation = citation.path("relation").asString("");
            String freshness = citation.path("freshness").asString("unknown");
            String quote = canonical(citation.path("quote").asString(""));
            String passage = passages.get(id);
            if (passage == null || !seen.add(id) || !RELATIONS.contains(relation) || !FRESHNESS.contains(freshness)
                || quote.isBlank() || !canonical(passage).contains(quote)
                || !canonical(pages.get(Integer.parseInt(id.substring(1)) - 1).text()).contains(quote)) {
                return false;
            }
            matching |= switch (verdict) {
                case "supported" -> "supporting".equals(relation) && !"outdated".equals(freshness);
                case "contradicted" -> "contradicting".equals(relation) && !"outdated".equals(freshness);
                case "outdated" -> !"contextual".equals(relation);
                default -> false;
            };
        }
        return matching;
    }

    private CheckStore.Result unavailable(JsonNode claim, List<Providers.Page> pages, String reason) {
        var evidence = pages.stream().map(page -> new CheckStore.Evidence(page,
            ApiInput.truncate(page.text(), 280), "contextual", NullNode.getInstance())).toList();
        return new CheckStore.Result(claim, evidence, null, null, json.createArrayNode(), reason);
    }

    private static String canonical(String text) {
        return String.join(" ", PassageText.words(PassageText.clean(text)));
    }

    private ObjectNode modelTask(CheckStore.Job job, String id, String phase, String model, Integer position) {
        return task(job, id, "ai", phase, position).put("requestedModel", model).put("modelName", providers.modelName(model));
    }

    private ObjectNode task(CheckStore.Job job, String id, String kind, String phase, Integer position) {
        return job.progress().addObject().put("id", id).put("task", phase).put("kind", kind)
            .put("status", "running").put("startedAt", now()).put("claimPosition", position);
    }

    private void finishModel(ObjectNode event, String model) {
        event.put("actualModel", model).put("actualModelName", providers.modelName(model));
        finish(event, "completed", null);
    }

    private static void finish(ObjectNode event, String status, String summary) {
        event.put("status", status).put("finishedAt", now());
        if (summary != null) {
            event.put("summary", summary);
        }
    }

    private static String now() {
        return CheckStore.utc(OffsetDateTime.now(ZoneOffset.UTC));
    }

    private static String inputTag(String tag, String data) {
        return inputTag(tag, data, "");
    }

    private static String inputTag(String tag, String data, String attributes) {
        return "<" + tag + attributes + ">\n" + data.replace("</" + tag, "< /" + tag) + "\n</" + tag + ">";
    }
}
