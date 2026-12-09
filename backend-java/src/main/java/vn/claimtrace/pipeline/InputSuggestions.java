package vn.claimtrace.pipeline;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.claimtrace.api.ApiInput;
import vn.claimtrace.api.ApiProblem;
import vn.claimtrace.api.SessionAuthenticator;
import vn.claimtrace.history.HistoryService;
import vn.claimtrace.history.PassageText;

@RestController
class InputSuggestions {
    private static final Set<String> DECLINED = Set.of("prompt_injection", "spam", "out_of_scope");
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final JdbcClient db;
    private final JsonMapper json;
    private final Providers providers;
    private final SessionAuthenticator auth;
    private final HistoryService history;

    InputSuggestions(JdbcClient db, JsonMapper json, Providers providers, SessionAuthenticator auth, HistoryService history) {
        this.db = db;
        this.json = json;
        this.providers = providers;
        this.auth = auth;
        this.history = history;
    }

    @PostMapping("/api/check/{id}/input-suggestions")
    Map<String, JsonNode> suggest(@PathVariable String id, HttpServletRequest request) {
        String user = auth.requireUser(request);
        var check = history.detail(user, id);
        if (!"completed".equals(check.path("status").asString()) || !check.path("claims").isEmpty()) {
            throw ApiInput.invalid("Suggestions are available for completed inputs without claims.");
        }
        if (DECLINED.contains(check.path("inputCategory").asString(""))) {
            return Map.of("suggestions", json.createArrayNode());
        }
        if (check.path("inputSuggestions").isArray()) {
            return Map.of("suggestions", check.get("inputSuggestions"));
        }
        if (!running.add(id)) {
            throw new ApiProblem(HttpStatus.CONFLICT, "Suggestions are already being generated.");
        }
        try {
            var access = providers.access(user, check.path("apiProvider"));
            if (!providers.isConfigured(access)) {
                throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "Suggestions are temporarily unavailable.");
            }
            var input = new StringBuilder();
            if ("url".equals(check.path("inputType").asString())) {
                input.append(check.path("title").asString(""));
            } else {
                input.append(check.path("inputText").asString(""));
                check.path("files").forEach(file -> input.append("\n\n").append(file.path("text").asString("")));
            }
            String text = ApiInput.truncate(input.toString().strip(), 5000);
            var suggestions = json.createArrayNode();
            if (!text.isEmpty()) {
                var result = providers.complete(access, providers.extractionModel(access), true, "input_suggestions", Providers.tagged("input", text) + "\n\n");
                var seen = new HashSet<String>();
                seen.add(normalize(text).toLowerCase(Locale.ROOT));
                for (var item : result.body().path("suggestions")) {
                    String suggestion = normalize(item.asString(""));
                    if (ApiInput.length(suggestion) >= 20 && ApiInput.length(suggestion) <= 240
                        && suggestion.endsWith("?") && seen.add(suggestion.toLowerCase(Locale.ROOT))) {
                        suggestions.add(suggestion);
                        if (suggestions.size() == 3) {
                            break;
                        }
                    }
                }
            }
            db.sql("""
                update checks set input_suggestions = cast(:value as json)
                where id = :id and user_id = :user and input_suggestions is null
                """).param("value", suggestions.toString()).param("id", id).param("user", user).update();
            var saved = db.sql("select input_suggestions from checks where id = :id and user_id = :user")
                .param("id", id).param("user", user).query(String.class).optional().orElseThrow(ApiProblem::notFound);
            return Map.of("suggestions", json.readTree(saved));
        } catch (ApiProblem problem) {
            throw problem;
        } catch (RuntimeException unavailable) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "Suggestions are temporarily unavailable.");
        } finally {
            running.remove(id);
        }
    }

    private static String normalize(String value) {
        return String.join(" ", PassageText.words(value));
    }
}
