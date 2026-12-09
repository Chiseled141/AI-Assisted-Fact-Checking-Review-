package vn.claimtrace.history;

import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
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

@Service
class Corrections {
    private static final Set<String> LABELS = Set.of("supported", "contradicted", "outdated", "insufficient_evidence");
    private static final Set<String> FRESHNESS = Set.of("current", "outdated", "unknown");
    private static final String REASON = "Explain why in at least 10 characters.";
    private static final String ATTACHMENTS = "Attach at most 3 images, each within the size limit.";
    private static final String EVIDENCE = "A correction can only cite evidence saved for this claim.";

    record Correction(JsonNode claim, ObjectNode revision) {}
    private record Owner(String check, String username) {}

    private final JdbcClient db;
    private final JsonMapper json;
    private final HistoryJson output;
    private final HistoryService history;

    Corrections(JdbcClient db, JsonMapper json, HistoryJson output, HistoryService history) {
        this.db = db;
        this.json = json;
        this.output = output;
        this.history = history;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    Correction publish(String user, String claim, JsonNode body) {
        // Corrections and deletion take the same parent lock. Read the version in a new statement
        // after acquiring it so a writer that waited sees the version committed by its predecessor.
        var owner = db.sql("""
            select ch.id, u.username from checks ch join claims c on c.check_id = ch.id
            join users u on u.id = ch.user_id
            where ch.user_id = :user and c.id = :claim for update of ch
            """).param("user", user).param("claim", claim)
            .query((row, index) -> new Owner(row.getString("id"), row.getString("username")))
            .optional().orElseThrow(ApiProblem::notFound);
        var expected = ApiInput.field(body, "expectedVersion", "expected_version");
        if (!expected.isIntegralNumber() || !expected.canConvertToInt()) {
            throw ApiInput.invalid("Enter the expected version.");
        }
        int current = db.sql("select coalesce(max(version), 0) from verdicts where claim_id = :claim")
            .param("claim", claim).query(Integer.class).single();
        if (expected.asInt() != current) {
            throw new ApiProblem(HttpStatus.CONFLICT, Map.of("expectedVersion", expected.asInt(), "currentVersion", current));
        }

        String verdict = body.path("verdict").asString("");
        if (!LABELS.contains(verdict)) {
            throw ApiInput.invalid("Choose a valid verdict.");
        }
        String reason = ApiInput.text(body.path("reason"), Integer.MAX_VALUE, REASON).strip();
        if (ApiInput.length(reason) < 10 || ApiInput.length(reason) > 1000) {
            throw ApiInput.invalid(REASON);
        }
        List<String> cited = ApiInput.strings(ApiInput.field(body, "evidenceIds", "evidence_ids"), EVIDENCE);
        var known = db.sql("select id from evidence where claim_id = :claim").param("claim", claim).query(String.class).set();
        if (!known.containsAll(cited)) {
            throw ApiInput.invalid(EVIDENCE);
        }

        var freshness = json.createObjectNode();
        var values = ApiInput.field(body, "citationFreshness", "citation_freshness");
        if (!values.isMissingNode() && !values.isObject()) {
            throw ApiInput.invalid("Enter a valid citation freshness judgment.");
        }
        for (var value : values.properties()) {
            String status = value.getValue().path("status").asString("");
            var note = value.getValue().path("reason");
            if (!FRESHNESS.contains(status) || (!note.isString() && !note.isNull() && !note.isMissingNode())) {
                throw ApiInput.invalid("Enter a valid citation freshness judgment.");
            }
            freshness.set(value.getKey(), json.createObjectNode().put("status", status).put("reason", note.asString(null)));
        }

        JsonNode attachments = attachments(body.path("attachments"));
        var revision = db.sql("""
            insert into verdicts (id, claim_id, version, kind, label, explanation, evidence_ids, citation_freshness,
                attachments, author, created_at)
            values (:id, :claim, :version, 'human_correction', :label, :reason, cast(:cited as json),
                cast(:freshness as json), cast(:attachments as json), :author, now())
            returning *
            """).param("id", ApiInput.id("ver")).param("claim", claim).param("version", current + 1)
            .param("label", verdict).param("reason", reason).param("cited", json.valueToTree(cited).toString())
            .param("freshness", freshness.toString()).param("attachments", attachments.isEmpty() ? "null" : attachments.toString())
            .param("author", owner.username()).query((row, index) -> output.revision(row)).single();
        var updated = history.detail(user, owner.check()).path("claims").valueStream()
            .filter(item -> claim.equals(item.path("id").asString())).findFirst().orElseThrow(ApiProblem::notFound);
        return new Correction(updated, revision);
    }

    private JsonNode attachments(JsonNode input) {
        if (!input.isMissingNode() && (!input.isArray() || input.size() > 3)) {
            throw ApiInput.invalid(ATTACHMENTS);
        }
        var result = json.createArrayNode();
        for (var item : input) {
            String url = ApiInput.text(ApiInput.field(item, "dataUrl", "data_url"), 900_000, ATTACHMENTS);
            if (!url.startsWith("data:image/") || !item.path("size").isIntegralNumber() || !item.path("size").canConvertToLong()) {
                throw ApiInput.invalid(ATTACHMENTS);
            }
            result.addObject().put("id", ApiInput.text(item.path("id"), Integer.MAX_VALUE, ATTACHMENTS))
                .put("name", ApiInput.text(item.path("name"), Integer.MAX_VALUE, ATTACHMENTS))
                .put("type", ApiInput.text(item.path("type"), Integer.MAX_VALUE, ATTACHMENTS))
                .put("size", item.path("size").asLong()).put("dataUrl", url);
        }
        return result;
    }
}

@RestController
class CorrectionApi {
    private final Corrections corrections;
    private final SessionAuthenticator auth;

    CorrectionApi(Corrections corrections, SessionAuthenticator auth) {
        this.corrections = corrections;
        this.auth = auth;
    }

    @PostMapping("/api/claims/{id}/corrections")
    @ResponseStatus(HttpStatus.CREATED)
    Corrections.Correction publish(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
        return corrections.publish(auth.requireUser(request), id, body);
    }
}
