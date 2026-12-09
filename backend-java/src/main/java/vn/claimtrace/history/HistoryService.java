package vn.claimtrace.history;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.api.ApiProblem;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class HistoryService {
    private static final String CHECK_COLUMNS = """
        ch.id, ch.title, ch.input_type, ch.input_text, ch.input_url, ch.files, ch.article,
        ch.status, ch.created_at, ch.updated_at, ch.error_message, ch.judge_ids, ch.api_provider,
        ch.progress, case when ch.status = 'completed'
            then (select count(*) from claims c where c.check_id = ch.id) end as claim_count
        """;
    private static final String REVISION_COLUMNS = """
        v.id, v.claim_id, v.version, v.kind, v.label, v.explanation, v.translations,
        v.evidence_ids, v.citation_freshness, v.attachments, v.model, v.judges, v.author, v.created_at
        """;
    private static final Map<String, String> CLAIM_JSON_FIELDS = Map.ofEntries(
        Map.entry("priceChart", "price_chart"),
        Map.entry("stockHeatmapMarkets", "stock_heatmap_markets"),
        Map.entry("locationMap", "location_map"),
        Map.entry("incidentMap", "incident_map"),
        Map.entry("countryMap", "country_map"),
        Map.entry("populationPyramid", "population_pyramid"),
        Map.entry("seatChart", "seat_chart"),
        Map.entry("pieChart", "pie_chart"),
        Map.entry("barChart", "bar_chart"),
        Map.entry("routeMap", "route_map"),
        Map.entry("matchResult", "match_result"),
        Map.entry("electionMap", "election_map"),
        Map.entry("translations", "translations")
    );

    private final JdbcClient db;
    private final HistoryJson json;

    HistoryService(JdbcClient db, HistoryJson json) {
        this.db = db;
        this.json = json;
    }

    record CheckPage(List<ObjectNode> items, long page, int pageSize, long total, long totalPages) {}
    record Stats(long checks, Map<String, Long> labelDistribution, Double averageSeconds) {}
    record Evidence(String id, String claimId, String sourceTitle, String publisher, String url,
                    String excerpt, EvidenceExcerpt.Table table, JsonNode translations, String publishedAt,
                    String retrievedAt, String imageUrl, String relation) {}

    CheckPage list(String userId, String query, String status, long page, int pageSize) {
        var params = new HashMap<String, Object>();
        params.put("user", userId);
        String where = " from checks ch where ch.user_id = :user";
        if (!query.isBlank()) {
            where += " and (ch.title ilike :pattern or ch.input_text ilike :pattern or ch.input_url ilike :pattern)";
            params.put("pattern", "%" + query.strip() + "%");
        }
        switch (status) {
            case "processing" -> where += " and ch.status not in ('completed', 'failed', 'stopped')";
            case "completed", "failed" -> {
                where += " and ch.status = :status";
                params.put("status", status);
            }
            default -> { } // FastAPI treats any other status as all.
        }

        long total = db.sql("select count(*)" + where).params(params).query(Long.class).single();
        long totalPages = total / pageSize + (total % pageSize == 0 ? 0 : 1);
        if (page > totalPages) {
            return new CheckPage(List.of(), page, pageSize, total, totalPages);
        }
        List<ObjectNode> items = db.sql("select " + CHECK_COLUMNS + where
                + " order by ch.created_at desc offset :offset limit :limit")
            .params(params)
            .param("offset", (page - 1) * pageSize)
            .param("limit", pageSize)
            .query((row, index) -> summary(row))
            .list();
        return new CheckPage(items, page, pageSize, total, totalPages);
    }

    public ObjectNode detail(String userId, String checkId) {
        var detail = db.sql("select " + CHECK_COLUMNS + """
            , ch.input_suggestions, ch.review
            from checks ch where ch.id = :check and ch.user_id = :user
            """)
            .param("check", checkId)
            .param("user", userId)
            .query((row, index) -> {
                var check = summary(row);
                check.set("inputSuggestions", json.column(row, "input_suggestions"));
                check.set("progress", json.progress(json.column(row, "progress")));
                check.set("review", json.review(json.column(row, "review")));
                return check;
            })
            .optional()
            .orElseThrow(ApiProblem::notFound);

        var claims = db.sql("""
            select c.*, coalesce((select json_agg(e.id order by e.position)
                from evidence e where e.claim_id = c.id), '[]'::json) as evidence_ids
            from claims c where c.check_id = :check
            order by c.position
            """)
            .param("check", checkId)
            .query((row, index) -> claim(row))
            .list();

        var latest = new HashMap<String, ObjectNode>();
        if (!claims.isEmpty()) {
            db.sql("select distinct on (v.claim_id) " + REVISION_COLUMNS + """
                from verdicts v join claims c on c.id = v.claim_id where c.check_id = :check
                order by v.claim_id, v.version desc, v.id desc
                """)
                .param("check", checkId)
                .query(row -> {
                    latest.put(row.getString("claim_id"), json.revision(row));
                });
        }
        for (ObjectNode claim : claims) {
            JsonNode revision = latest.get(claim.path("id").asString());
            claim.set("current", revision);
            claim.put("currentVersion", revision == null ? 0 : revision.path("version").asInt());
        }
        detail.putArray("claims").addAll(claims);
        detail.putArray("messages").addAll(messages(checkId));
        return detail;
    }

    List<ObjectNode> revisions(String userId, String claimId) {
        requireOwnedClaim(userId, claimId);
        return db.sql("select " + REVISION_COLUMNS + """
            from verdicts v where v.claim_id = :claim
            order by v.version, v.id
            """)
            .param("claim", claimId)
            .query((row, index) -> json.revision(row))
            .list();
    }

    List<Evidence> evidence(String userId, String claimId) {
        requireOwnedClaim(userId, claimId);
        return db.sql("""
            select e.id, e.claim_id, e.excerpt, e.translations, e.relation, c.text as claim_text,
                s.title, s.publisher, s.url, s.text as source_text, s.published_at, s.retrieved_at, s.image_url
            from evidence e join claims c on c.id = e.claim_id join sources s on s.id = e.source_id
            where e.claim_id = :claim order by e.position
            """)
            .param("claim", claimId)
            .query((row, index) -> {
                String original = row.getString("excerpt");
                var display = EvidenceExcerpt.fromSavedSource(original, row.getString("source_text"), row.getString("claim_text"));
                return new Evidence(
                    row.getString("id"), claimId, row.getString("title"), row.getString("publisher"), row.getString("url"),
                    display.excerpt(), display.table(), original.equals(display.excerpt()) ? json.column(row, "translations") : null,
                    row.getString("published_at"), HistoryJson.time(row, "retrieved_at"), row.getString("image_url"),
                    row.getString("relation")
                );
            })
            .list();
    }

    private void requireOwnedClaim(String userId, String claimId) {
        boolean owned = db.sql("""
            select exists(select 1 from claims c join checks ch on ch.id = c.check_id
                where c.id = :claim and ch.user_id = :user)
            """)
            .param("claim", claimId)
            .param("user", userId)
            .query(Boolean.class)
            .single();
        if (!owned) {
            throw ApiProblem.notFound();
        }
    }

    Stats stats(String userId) {
        var labels = new HashMap<String, Long>();
        db.sql("""
            select v.label, count(*) as total
            from verdicts v join claims c on c.id = v.claim_id join checks ch on ch.id = c.check_id
            where v.version = 1 and ch.user_id = :user
            group by v.label
            """)
            .param("user", userId)
            .query(row -> {
                labels.put(row.getString("label"), row.getLong("total"));
            });
        return db.sql("""
            select count(*) as checks,
                cast(avg(extract(epoch from completed_at - created_at)) as double precision) as average_seconds
            from checks where user_id = :user
            """)
            .param("user", userId)
            .query((row, index) -> new Stats(row.getLong("checks"), labels, row.getObject("average_seconds", Double.class)))
            .single();
    }

    private ObjectNode summary(ResultSet row) throws SQLException {
        var check = json.object();
        check.put("id", row.getString("id"));
        check.put("title", row.getString("title"));
        check.put("inputType", row.getString("input_type"));
        check.put("inputText", row.getString("input_text"));
        check.put("inputUrl", row.getString("input_url"));
        check.set("files", json.files(json.column(row, "files")));
        check.set("article", json.column(row, "article"));
        check.put("status", row.getString("status"));
        check.put("createdAt", HistoryJson.time(row, "created_at"));
        check.put("updatedAt", HistoryJson.time(row, "updated_at"));
        Long count = row.getObject("claim_count", Long.class);
        check.put("claimCount", count);
        check.put("errorMessage", row.getString("error_message"));
        check.set("judgeIds", json.column(row, "judge_ids"));
        check.set("apiProvider", json.summaryProvider(json.column(row, "api_provider")));
        String inputCategory = null;
        if (count != null && count == 0) {
            var progress = json.column(row, "progress");
            for (int idx = progress.size() - 1; idx >= 0; idx--) {
                var category = progress.path(idx).path("inputCategory").asString("");
                if (!category.isEmpty()) {
                    inputCategory = category;
                    break;
                }
            }
        }
        check.put("inputCategory", inputCategory);
        return check;
    }

    private ObjectNode claim(ResultSet row) throws SQLException {
        var claim = json.object();
        claim.put("id", row.getString("id"));
        claim.put("checkId", row.getString("check_id"));
        claim.put("position", row.getInt("position"));
        claim.put("text", row.getString("text"));
        claim.put("topic", row.getString("topic"));
        claim.put("timeContext", row.getString("time_context"));
        claim.put("status", row.getString("status"));
        claim.set("evidenceIds", json.column(row, "evidence_ids"));
        claim.put("unavailableReason", row.getString("unavailable_reason"));
        claim.put("rephrasedFrom", row.getString("rephrased_from"));
        for (var field : CLAIM_JSON_FIELDS.entrySet()) {
            claim.set(field.getKey(), json.column(row, field.getValue()));
        }
        return claim;
    }

    private List<ObjectNode> messages(String checkId) {
        var messages = db.sql("""
            select id, question, answer, model, created_at, files, sources, reference
            from check_messages where check_id = :check order by created_at
            """)
            .param("check", checkId)
            .query((row, index) -> json.message(row))
            .list();

        // Older messages stored a question as a reference instead of the earlier answer.
        var byQuestion = new HashMap<String, ObjectNode>();
        for (var message : messages) {
            var reference = message.path("reference");
            if ("message".equals(reference.path("kind").asString())) {
                message.set("reference", json.answerReference(byQuestion.get(reference.path("title").asString())));
            }
            String question = message.path("question").asString();
            byQuestion.put(question, byQuestion.containsKey(question) ? null : message);
        }
        return messages;
    }
}
