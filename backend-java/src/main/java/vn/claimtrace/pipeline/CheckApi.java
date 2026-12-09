package vn.claimtrace.pipeline;

import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.api.ApiProblem;
import vn.claimtrace.api.ApiInput;
import vn.claimtrace.api.SessionAuthenticator;
import vn.claimtrace.history.PassageText;

@RestController
class CheckApi {
    private static final String MISSING_KEYS = "The server is missing its API keys, so it can’t run checks yet.";
    private final SessionAuthenticator auth;
    private final Providers providers;
    private final CheckStore store;
    private final JsonMapper json;
    private final int hourlyLimit;

    CheckApi(SessionAuthenticator auth, Providers providers, CheckStore store, JsonMapper json,
             @Value("${claimtrace.max-checks-per-hour}") int hourlyLimit) {
        this.auth = auth;
        this.providers = providers;
        this.store = store;
        this.json = json;
        this.hourlyLimit = hourlyLimit;
    }

    @GetMapping("/api/health")
    Map<String, Boolean> health() {
        return Map.of("ok", true, "canRunChecks", providers.configured());
    }

    @PostMapping("/api/check")
    ResponseEntity<ObjectNode> create(@RequestBody JsonNode body, HttpServletRequest request) {
        String user = auth.requireUser(request);
        String type = body.path("inputType").asString(body.path("input_type").asString(""));
        String text = body.path("text").asString("").strip();
        String url = body.path("url").asString("").strip();
        var files = ApiInput.files(body, json);
        String title;
        if ("url".equals(type)) {
            if (url.length() > 2048 || Providers.webHost(url) == null) {
                throw invalid("Enter a valid link.");
            }
            title = ApiInput.truncate(url.replaceFirst("^https?://", ""), 120);
        } else if ("text".equals(type)) {
            if (text.isEmpty() && files.isEmpty()) {
                throw invalid("Enter some text or attach a file.");
            }
            if (!ApiInput.truncate(body.path("text").asString(""), 5000).equals(body.path("text").asString(""))) {
                throw invalid("Text can be at most 5000 characters.");
            }
            String singleLine = String.join(" ", PassageText.words(text));
            title = singleLine.isEmpty() ? String.join(", ", files.valueStream().map(file -> file.path("name").asString()).toList())
                : ApiInput.truncate(singleLine, 80).equals(singleLine) ? singleLine : ApiInput.truncate(singleLine, 77) + "…";
        } else {
            throw invalid("Choose text or URL as the input type.");
        }

        var judgeNode = body.path("judgeIds");
        if (judgeNode.isMissingNode()) {
            judgeNode = body.path("judge_ids");
        }
        List<String> judges = judgeNode.isMissingNode() || judgeNode.isNull() ? List.of()
            : ApiInput.strings(judgeNode, "Pick exactly 2 different judges.");
        return ResponseEntity.accepted().body(store.create(user, type, title, "text".equals(type) ? text : null,
            "url".equals(type) ? url : null, files.isEmpty() ? NullNode.getInstance() : files, judges, hourlyLimit, providers));
    }

    @PostMapping("/api/check/{id}/review")
    ResponseEntity<Map<String, Boolean>> review(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
        String user = auth.requireUser(request);
        var check = store.owned(id, user, false);
        if (!providers.hasTavily() || !providers.isConfigured(providers.access(user, check.provider()))) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, MISSING_KEYS);
        }
        store.resume(id, user, body);
        return ResponseEntity.accepted().body(Map.of("ok", true));
    }

    @PostMapping("/api/check/{id}/stop")
    ResponseEntity<Map<String, Boolean>> stop(@PathVariable String id, HttpServletRequest request) {
        store.stop(id, auth.requireUser(request));
        return ResponseEntity.accepted().body(Map.of("ok", true));
    }

    static ApiProblem invalid(String reason) {
        return new ApiProblem(HttpStatus.UNPROCESSABLE_CONTENT, reason);
    }

}
