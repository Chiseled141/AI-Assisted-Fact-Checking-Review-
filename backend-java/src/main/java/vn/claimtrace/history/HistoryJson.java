package vn.claimtrace.history;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;

@Component
class HistoryJson {
    private static final Pattern CAMEL_CASE_BOUNDARY = Pattern.compile("[A-Z]");
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx");
    private static final DateTimeFormatter MICROSECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSSxxx");

    private final JsonMapper json;
    private final Map<String, String> judgeNames;

    HistoryJson(JsonMapper json) throws IOException {
        this.json = json;
        var names = new HashMap<String, String>();
        try (var config = new ClassPathResource("judges.json").getInputStream()) {
            for (JsonNode judge : json.readTree(config).path("options")) {
                names.putIfAbsent(judge.path("model").asString(), judge.path("name").asString());
            }
        }
        judgeNames = Map.copyOf(names);
    }

    ObjectNode object() {
        return json.createObjectNode();
    }

    JsonNode column(ResultSet row, String name) throws SQLException {
        String value = row.getString(name);
        return value == null ? NullNode.getInstance() : json.readTree(value);
    }

    static String time(ResultSet row, String name) throws SQLException {
        var time = row.getObject(name, OffsetDateTime.class).withOffsetSameInstant(ZoneOffset.UTC);
        return (time.getNano() == 0 ? SECONDS : MICROSECONDS).format(time);
    }

    JsonNode summaryProvider(JsonNode stored) {
        if (stored.isNull()) {
            return stored;
        }
        var provider = fields(stored, "baseUrl", "model", "judgeModels", "supportsJsonMode");
        if (provider.get("supportsJsonMode").isNull()) {
            provider.put("supportsJsonMode", true);
        }
        return provider;
    }

    JsonNode files(JsonNode stored) {
        return arrayOrNull(stored, file -> fields(file, "name", "size", "text"));
    }

    ObjectNode revision(ResultSet row) throws SQLException {
        var revision = object();
        revision.put("id", row.getString("id"));
        revision.put("claimId", row.getString("claim_id"));
        revision.put("version", row.getInt("version"));
        revision.put("kind", row.getString("kind"));
        revision.put("verdict", row.getString("label"));
        revision.put("rationale", row.getString("explanation"));
        revision.set("translations", column(row, "translations"));
        var ids = column(row, "evidence_ids");
        revision.set("citedEvidenceIds", ids.isNull() ? json.createArrayNode() : ids);

        JsonNode freshness = column(row, "citation_freshness");
        if (freshness.isObject()) {
            var mapped = object();
            freshness.properties().forEach(entry -> mapped.set(entry.getKey(), fields(entry.getValue(), "status", "reason")));
            freshness = mapped;
        }
        revision.set("citationFreshness", freshness);
        revision.set("attachments", arrayOrNull(column(row, "attachments"),
            item -> fields(item, "id", "name", "type", "size", "dataUrl")));
        revision.set("model", column(row, "model"));
        revision.set("judges", arrayOrNull(column(row, "judges"), judge -> {
            var item = fields(judge, "judge", "verdict", "confidence", "review", "translations", "primary", "model");
            item.set("citations", arrayOrNull(judge.path("citations"),
                citation -> fields(citation, "evidenceId", "quote", "translations", "relation", "freshness")));
            return item;
        }));
        revision.put("author", row.getString("author"));
        revision.put("createdAt", time(row, "created_at"));
        return revision;
    }

    ArrayNode progress(JsonNode stored) {
        var progress = json.createArrayNode();
        for (JsonNode event : stored) {
            var item = fields(event, "id", "kind", "task", "status", "modelName", "requestedModel", "actualModel",
                "actualModelName", "service", "chart", "phase", "searchCount", "sourceCount", "sourceTarget",
                "stateCount", "startedAt", "finishedAt", "claimPosition", "claimCount", "inputCategory",
                "summary", "translations", "verdict");
            if (!event.has("kind")) {
                item.put("kind", "ai");
            }
            progress.add(item);
        }
        return progress;
    }

    JsonNode review(JsonNode stored) {
        if (stored.isNull()) {
            return stored;
        }
        // The stored review also contains private extraction data. Only the public fields leave the server.
        var review = fields(stored, "choose");
        review.set("claims", arrayOrNull(stored.path("claims"), claim -> fields(claim, "position", "text")));
        review.set("questions", arrayOrNull(stored.path("questions"), question -> fields(question, "claim", "question", "options")));
        var answer = stored.path("answer");
        if (!answer.isObject()) {
            review.putNull("answer");
            return review;
        }
        var result = fields(answer, "claim", "typedClaim", "selectedClaims");
        if (result.path("selectedClaims").isNull()) {
            result.remove("selectedClaims");
        }
        result.set("answers", answer.has("answers")
            ? arrayOrNull(answer.get("answers"), reply -> fields(reply, "claim", "answer"))
            : json.createArrayNode());
        review.set("answer", result);
        return review;
    }

    ObjectNode message(ResultSet row) throws SQLException {
        String model = row.getString("model");
        var message = object();
        message.put("id", row.getString("id"));
        message.put("question", row.getString("question"));
        message.put("answer", row.getString("answer"));
        message.put("modelName", model == null || model.isEmpty() ? null : judgeNames.getOrDefault(model, model));
        message.put("createdAt", time(row, "created_at"));
        var files = files(column(row, "files"));
        message.set("files", files.isNull() ? json.createArrayNode() : files);
        var sources = arrayOrNull(column(row, "sources"), source -> fields(source, "title", "url"));
        message.set("sources", sources.isNull() ? json.createArrayNode() : sources);
        var reference = column(row, "reference");
        message.set("reference", reference.isNull() ? reference : fields(reference, "kind", "title", "url", "modelName"));
        return message;
    }

    ObjectNode answerReference(JsonNode original) {
        String title = original == null ? "" : original.path("answer").asString().replaceAll("(?U)\\s+", " ").strip();
        if (title.codePointCount(0, title.length()) > 160) {
            title = title.substring(0, title.offsetByCodePoints(0, 157)) + "…";
        }
        var reference = object();
        reference.put("kind", "answer");
        reference.put("title", title);
        reference.putNull("url");
        reference.set("modelName", original == null ? NullNode.getInstance() : original.get("modelName"));
        return reference;
    }

    private ObjectNode fields(JsonNode stored, String... fields) {
        var result = object();
        for (String name : fields) {
            String snakeCase = CAMEL_CASE_BOUNDARY.matcher(name).replaceAll(match -> "_" + match.group().toLowerCase(java.util.Locale.ROOT));
            // Pydantic's alias wins when both the public and the Python spelling exist.
            result.set(name, stored.has(name) ? stored.get(name) : stored.get(snakeCase));
        }
        return result;
    }

    private JsonNode arrayOrNull(JsonNode stored, Function<JsonNode, JsonNode> mapping) {
        if (!stored.isArray()) {
            return NullNode.getInstance();
        }
        var result = json.createArrayNode();
        stored.forEach(item -> result.add(mapping.apply(item)));
        return result;
    }
}
