package vn.claimtrace.history;

import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import vn.claimtrace.api.ApiInput;
import vn.claimtrace.api.ApiProblem;
import vn.claimtrace.api.SessionAuthenticator;

@Service
class ManageChecks {
    private static final Set<String> DELETABLE = Set.of("completed", "failed", "stopped", "awaiting_input");
    private final JdbcClient db;

    ManageChecks(JdbcClient db) {
        this.db = db;
    }

    @Transactional
    void remove(String user, String id) {
        if (!DELETABLE.contains(lock(user, id))) {
            throw ApiInput.invalid("Stop this check before deleting it.");
        }
        removeRows(List.of(id));
    }

    @Transactional
    Map<String, Long> removeAll(String user) {
        var checks = db.sql("""
            select id from checks where user_id = :user and status in ('completed','failed','stopped','awaiting_input')
            order by id for update
            """).param("user", user).query(String.class).list();
        for (int from = 0; from < checks.size(); from += 500) {
            removeRows(checks.subList(from, Math.min(checks.size(), from + 500)));
        }
        long kept = db.sql("select count(*) from checks where user_id = :user").param("user", user).query(Long.class).single();
        return Map.of("deleted", (long) checks.size(), "kept", kept);
    }

    private void removeRows(List<String> ids) {
        for (String child : List.of("evidence", "verdicts")) {
            db.sql("delete from " + child + " where claim_id in (select id from claims where check_id in (:ids))")
                .param("ids", ids).update();
        }
        for (String child : List.of("claims", "sources", "feedback", "check_messages")) {
            db.sql("delete from " + child + " where check_id in (:ids)").param("ids", ids).update();
        }
        db.sql("delete from checks where id in (:ids)").param("ids", ids).update();
    }

    @Transactional
    void clear(String user, String id) {
        lock(user, id);
        int cleared = db.sql("delete from check_messages where check_id = :id").param("id", id).update();
        db.sql("update checks set cleared_followups = cleared_followups + :cleared, chat_generation = chat_generation + 1 where id = :id")
            .param("cleared", cleared).param("id", id).update();
    }

    @Transactional
    void feedback(String user, String id, JsonNode body) {
        var hint = body.path("helpful");
        if (!hint.isBoolean()) {
            throw ApiInput.invalid("Choose whether the check was helpful.");
        }
        var comment = body.path("comment");
        String text = comment.isMissingNode() || comment.isNull() ? null
            : ApiInput.text(comment, 1000, "Write a comment of at most 1000 characters.");
        lock(user, id);
        db.sql("insert into feedback (id,check_id,helpful,comment,created_at) values (:id,:check,:helpful,:comment,now())")
            .param("id", ApiInput.id("fbk")).param("check", id).param("helpful", hint.asBoolean())
            .param("comment", text, Types.VARCHAR).update();
    }

    private String lock(String user, String id) {
        return db.sql("select status from checks where id = :id and user_id = :user for update")
            .param("id", id).param("user", user).query(String.class).optional().orElseThrow(ApiProblem::notFound);
    }
}

@RestController
class ManageChecksApi {
    private final ManageChecks checks;
    private final SessionAuthenticator auth;

    ManageChecksApi(ManageChecks checks, SessionAuthenticator auth) {
        this.checks = checks;
        this.auth = auth;
    }

    @DeleteMapping("/api/check/{id}")
    Map<String, Boolean> remove(@PathVariable String id, HttpServletRequest request) {
        checks.remove(auth.requireUser(request), id);
        return Map.of("ok", true);
    }

    @DeleteMapping("/api/checks")
    Map<String, Long> removeAll(HttpServletRequest request) {
        return checks.removeAll(auth.requireUser(request));
    }

    @DeleteMapping("/api/check/{id}/messages")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void clear(@PathVariable String id, HttpServletRequest request) {
        checks.clear(auth.requireUser(request), id);
    }

    @PostMapping("/api/check/{id}/feedback")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Boolean> feedback(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
        checks.feedback(auth.requireUser(request), id, body);
        return Map.of("ok", true);
    }
}
