package vn.claimtrace.pipeline;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.api.ApiProblem;
import vn.claimtrace.api.ApiInput;

@Repository
class CheckStore {
    static final String ACTIVE = "('extracting', 'retrieving', 'assessing')";
    static final String STOPPED = "You stopped this check.";
    static final class Ended extends RuntimeException {}
    record Job(String id, Providers.Access access, String type, String text, String url, JsonNode files, List<String> judges,
               String researchModel, JsonNode options, String instructions, String language, JsonNode review, ArrayNode progress) {}
    record Evidence(Providers.Page page, String excerpt, String relation, JsonNode translations) {}
    record Result(JsonNode claim, List<Evidence> evidence, JsonNode verdict, String model, ArrayNode judges, String unavailableReason) {}

    private final JdbcClient db;
    private final JsonMapper json;

    CheckStore(JdbcClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    @Transactional
    ObjectNode create(String user, String type, String title, String text, String url, JsonNode files, List<String> judges,
                      int hourlyLimit, Providers providers) {
        var settings = db.sql("""
            select preferred_search_model_id, preferred_source_language, search_options, search_instructions, api_provider
            from users where id = :id for update
            """).param("id", user).query((row, index) -> new UserOptions(
                row.getString("preferred_search_model_id"), row.getString("preferred_source_language"), tree(row, "search_options"),
                row.getString("search_instructions"), tree(row, "api_provider")
            )).optional().orElseThrow(ApiProblem::unauthorized);
        var access = providers.access(user, settings.provider());
        if (!providers.hasTavily() || !providers.isConfigured(access)) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "The server is missing its API keys, so it can’t run checks yet.");
        }
        if (access.config() != null || judges.isEmpty()) {
            judges = providers.defaultJudges(access);
        }
        if (judges.size() != 2 || new java.util.HashSet<>(judges).size() != 2
            || judges.stream().anyMatch(id -> providers.judge(access, id) == null)) {
            throw ApiInput.invalid("Pick exactly 2 different judges.");
        }
        if (hourlyLimit > 0 && db.sql("""
            select count(*) from checks where user_id = :user and created_at > now() - interval '1 hour'
            """).param("user", user).query(Long.class).single() >= hourlyLimit) {
            throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, "Too many checks. Please try again later.");
        }
        var options = settings.options() instanceof ObjectNode saved ? saved.deepCopy() : json.createObjectNode();
        options.put("preferred_source_language", settings.language());
        String id = ApiInput.id("chk");
        var now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        var chosenModel = settings.searchModel() == null ? null : providers.judge(access, settings.searchModel());
        db.sql("""
            insert into checks (id,user_id,title,input_type,input_text,input_url,files,status,runner,
                judge_ids,search_model,search_options,search_instructions,api_provider,created_at,updated_at)
            values (:id,:user,:title,:type,:text,:url,cast(:files as json),'queued','java',
                cast(:judges as json),:model,cast(:options as json),:instructions,cast(:provider as json),:now,:now)
            """)
            .param("id", id).param("user", user).param("title", title).param("type", type)
            .param("text", text, Types.VARCHAR).param("url", url, Types.VARCHAR).param("files", files.toString())
            .param("judges", json.valueToTree(judges).toString())
            .param("model", access.config() != null ? access.config().model() : chosenModel == null ? providers.researchModel : chosenModel.model())
            .param("provider", settings.provider().toString())
            .param("options", options.toString()).param("instructions", settings.instructions(), Types.VARCHAR)
            .param("now", now).update();

        var result = json.createObjectNode();
        result.put("id", id).put("title", title).put("inputType", type).put("inputText", text).put("inputUrl", url);
        result.put("status", "queued").put("createdAt", utc(now)).put("updatedAt", utc(now));
        result.set("files", files);
        result.set("judgeIds", json.valueToTree(judges));
        for (String key : List.of("article", "claimCount", "errorMessage", "inputCategory")) {
            result.putNull(key);
        }
        result.set("apiProvider", json.valueToTree(access.config()));
        return result;
    }

    private record UserOptions(String searchModel, String language, JsonNode options, String instructions, JsonNode provider) {}

    Job claimNext(Providers providers) {
        return db.sql("""
            with next_check as (
                select id from checks where runner = 'java' and status = 'queued'
                order by created_at, id limit 1 for update skip locked
            )
            update checks ch set status = 'extracting', worker_started_at = now(), updated_at = now()
            from next_check, users u where ch.id = next_check.id and ch.user_id = u.id
            returning ch.*, u.preferred_source_language
            """).query((row, index) -> {
                var progress = tree(row, "progress");
                var options = tree(row, "search_options");
                return new Job(row.getString("id"), providers.access(row.getString("user_id"), tree(row, "api_provider")), row.getString("input_type"), row.getString("input_text"),
                    row.getString("input_url"), tree(row, "files"), tree(row, "judge_ids").valueStream().map(JsonNode::asString).toList(),
                    row.getString("search_model"), options, row.getString("search_instructions"),
                    options.path("preferred_source_language").asString(row.getString("preferred_source_language")),
                    tree(row, "review"), progress instanceof ArrayNode a ? a : json.createArrayNode());
            }).optional().orElse(null);
    }

    void expireAbandoned() {
        db.sql("""
            update checks set status = 'failed', error_message = 'The server stopped before completing this check.',
                updated_at = now(), worker_started_at = null,
                progress = (select coalesce(json_agg(case when task->>'status' = 'running'
                    then (task::jsonb || jsonb_build_object('status','failed','summary','The server stopped before completing this check.',
                        'finishedAt',now()))::json else task end), '[]'::json)
                    from json_array_elements(coalesce(nullif(progress::text, 'null'), '[]')::json) task)
            where runner = 'java' and worker_started_at < now() - interval '15 minutes' and status in
            """ + ACTIVE).update();
    }

    void live(Job job, String status) {
        if (db.sql("""
            update checks set status = :status, progress = cast(:progress as json), updated_at = now(),
                worker_started_at = now() where id = :id and runner = 'java' and status in
            """ + ACTIVE).param("id", job.id()).param("status", status).param("progress", job.progress().toString()).update() == 0) {
            throw new Ended();
        }
    }

    void article(Job job, Providers.Page page) {
        var article = json.createObjectNode().put("title", page.title()).put("publisher", page.host());
        article.put("publishedAt", page.publishedAt());
        db.sql("""
            update checks set article = cast(:article as json), title = :title
            where id = :id and runner = 'java' and status = 'extracting'
            """).param("article", article.toString()).param("title", page.title()).param("id", job.id()).update();
    }

    void awaitReview(Job job, JsonNode review) {
        db.sql("""
            update checks set review = cast(:review as json), status = 'awaiting_input', worker_started_at = null,
                updated_at = now() where id = :id and status = 'extracting' and runner = 'java'
            """).param("id", job.id()).param("review", review.toString()).update();
    }

    void fail(Job job, String message) {
        closeTasks(job.progress(), message);
        db.sql("""
            update checks set status = 'failed', error_message = :message, worker_started_at = null,
                progress = cast(:progress as json), updated_at = now() where id = :id and runner = 'java' and status in
            """ + ACTIVE).param("id", job.id()).param("message", message).param("progress", job.progress().toString()).update();
    }

    @Transactional
    void complete(Job job, List<Result> results, List<ObjectNode> visuals, Providers providers) {
        int updated = db.sql("""
            update checks set status = 'completed', completed_at = now(), updated_at = now(), worker_started_at = null,
                review = cast(:review as json), progress = cast(:progress as json)
            where id = :id and runner = 'java' and status in
            """ + ACTIVE).param("id", job.id()).param("progress", job.progress().toString())
            .param("review", publicReview(job.review()).toString()).update();
        if (updated == 0) {
            throw new Ended();
        }
        for (int index = 0; index < results.size(); index++) {
            save(job, index + 1, results.get(index), visuals.get(index), providers);
        }
    }

    private JsonNode publicReview(JsonNode review) {
        if (review instanceof ObjectNode object) {
            var copy = object.deepCopy();
            copy.remove("extracted");
            return copy;
        }
        return NullNode.getInstance();
    }

    private void save(Job job, int position, Result result, ObjectNode visuals, Providers providers) {
        String claimId = ApiInput.id("clm");
        var item = result.claim();
        db.sql("""
            insert into claims (id,check_id,position,text,topic,time_context,checkworthy_score,status,translations,unavailable_reason,pie_chart,bar_chart,location_map)
            values (:id,:check,:position,:text,:topic,:time,:score,:status,cast(:translations as json),:reason,cast(:pie as json),cast(:bar as json),cast(:location as json))
            """).param("id", claimId).param("check", job.id()).param("position", position)
            .param("text", item.path("text").asString()).param("topic", item.path("topic").asString(null), Types.VARCHAR)
            .param("time", item.path("event_date").asString(item.path("time_context").asString(null)), Types.VARCHAR)
            .param("score", item.path("checkworthiness").asDouble(0))
            .param("status", result.unavailableReason() == null ? "assessed" : "unavailable")
            .param("reason", result.unavailableReason(), Types.VARCHAR)
            .param("pie", visuals.path("pie_chart").isMissingNode() ? null : visuals.get("pie_chart").toString(), Types.VARCHAR)
            .param("bar", visuals.path("bar_chart").isMissingNode() ? null : visuals.get("bar_chart").toString(), Types.VARCHAR)
            .param("location", visuals.path("location_map").isMissingNode() ? null : visuals.get("location_map").toString(), Types.VARCHAR)
            .param("translations", translations(item, "text").toString()).update();

        var ids = new java.util.HashMap<String, String>();
        for (int index = 0; index < result.evidence().size(); index++) {
            var evidence = result.evidence().get(index);
            String source = ApiInput.id("src");
            String saved = ApiInput.id("evd");
            db.sql("""
                insert into sources (id,check_id,url,title,publisher,text,published_at,retrieved_at)
                values (:id,:check,:url,:title,:publisher,:text,:date,now())
                """).param("id", source).param("check", job.id()).param("url", evidence.page().url())
                .param("title", evidence.page().title()).param("publisher", evidence.page().host())
                .param("text", evidence.page().text()).param("date", evidence.page().publishedAt(), Types.VARCHAR).update();
            db.sql("""
                insert into evidence (id,claim_id,source_id,position,excerpt,relation,translations)
                values (:id,:claim,:source,:position,:excerpt,:relation,cast(:translations as json))
                """).param("id", saved).param("claim", claimId).param("source", source).param("position", index + 1)
                .param("excerpt", evidence.excerpt()).param("relation", evidence.relation())
                .param("translations", evidence.translations().toString()).update();
            ids.put("E" + (index + 1), saved);
        }

        var verdict = result.verdict();
        if (verdict == null) {
            return;
        }
        var cited = json.createArrayNode();
        var freshness = json.createObjectNode();
        for (var citation : verdict.path("citations")) {
            if (!"contextual".equals(citation.path("relation").asString())) {
                String saved = ids.get(citation.path("evidence_id").asString());
                cited.add(saved);
                freshness.set(saved, json.createObjectNode().put("status", citation.path("freshness").asString("unknown"))
                    .put("reason", citation.path("freshness_reason").asString(null)));
            }
        }
        var judges = result.judges();
        for (var judge : judges) {
            for (var citation : judge.path("citations")) {
                var object = (ObjectNode) citation;
                object.put("evidence_id", ids.get(object.path("evidence_id").asString()));
            }
        }
        JsonNode meta = result.model() == null ? NullNode.getInstance()
            : json.createObjectNode().put("name", result.model()).put("promptVersion", "v60-java");
        db.sql("""
            insert into verdicts (id,claim_id,version,kind,label,explanation,translations,evidence_ids,
                citation_freshness,model,judges,author,created_at)
            values (:id,:claim,1,'ai_assessment',:label,:explanation,cast(:translations as json),cast(:evidence as json),
                cast(:freshness as json),cast(:model as json),cast(:judges as json),:author,now())
            """).param("id", ApiInput.id("ver")).param("claim", claimId).param("label", verdict.path("verdict").asString())
            .param("explanation", verdict.path("review").asString()).param("translations", translations(verdict, "review").toString())
            .param("evidence", cited.toString()).param("freshness", freshness.toString()).param("model", meta.toString())
            .param("judges", judges.isEmpty() ? "null" : judges.toString())
            .param("author", result.model() == null ? "ClaimTrace" : "AI · " + providers.modelName(result.model())).update();
    }

    record Owned(String status, JsonNode review, JsonNode progress, JsonNode provider) {}

    Owned owned(String check, String user, boolean lock) {
        return db.sql("select status,review,progress,api_provider from checks where id = :id and user_id = :user"
                + (lock ? " for update" : "")).param("id", check).param("user", user)
            .query((row, index) -> new Owned(row.getString("status"), tree(row, "review"),
                tree(row, "progress"), tree(row, "api_provider"))).optional().orElseThrow(ApiProblem::notFound);
    }

    @Transactional
    void resume(String check, String user, JsonNode body) {
        var owned = owned(check, user, true);
        if (!"awaiting_input".equals(owned.status()) || !(owned.review() instanceof ObjectNode review)) {
            throw ApiInput.invalid("This check is no longer waiting for an answer.");
        }
        review.set("answer", ReviewAnswer.validate(review, body, json));
        db.sql("""
            update checks set review = cast(:review as json), status = 'queued', runner = 'java', updated_at = now()
            where id = :id
            """).param("id", check).param("review", review.toString()).update();
    }

    @Transactional
    void stop(String check, String user) {
        var owned = owned(check, user, true);
        var progress = owned.progress() instanceof ArrayNode array ? array : json.createArrayNode();
        closeTasks(progress, STOPPED);
        db.sql("""
            update checks set status = 'stopped', error_message = :error, progress = cast(:progress as json),
                updated_at = now(), worker_started_at = null
            where id = :id and status not in ('completed','failed','stopped')
            """).param("id", check).param("error", STOPPED).param("progress", progress.toString()).update();
    }

    void closeTasks(ArrayNode progress, String reason) {
        for (var event : progress) {
            if (event instanceof ObjectNode task && "running".equals(task.path("status").asString())) {
                task.put("status", "failed").put("summary", reason).put("finishedAt", utc(OffsetDateTime.now(ZoneOffset.UTC)));
            }
        }
    }

    JsonNode translations(JsonNode reply, String key) {
        var values = json.createObjectNode();
        String original = reply.path(key).asString("");
        for (String language : List.of("en", "vi")) {
            String translated = reply.path(key + "_" + language).asString("").strip();
            if (!translated.isEmpty() && !translated.equals(original)) {
                values.put(language, translated);
            }
        }
        return values.isEmpty() ? NullNode.getInstance() : values;
    }

    private JsonNode tree(ResultSet row, String name) throws SQLException {
        String raw = row.getString(name);
        return raw == null ? NullNode.getInstance() : json.readTree(raw);
    }

    static String utc(OffsetDateTime value) {
        return java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(value).replace("Z", "+00:00");
    }
}
