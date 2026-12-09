package vn.claimtrace.pipeline;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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
import vn.claimtrace.api.FastApiFallback;
import vn.claimtrace.api.SessionAuthenticator;
import vn.claimtrace.history.PassageText;

@RestController
class CheckApi {
    private static final String MISSING_KEYS = "The server is missing its API keys, so it can’t run checks yet.";
    private final SessionAuthenticator auth;
    private final Providers providers;
    private final CheckStore store;
    private final FastApiFallback legacy;
    private final JsonMapper json;
    private final int hourlyLimit;

    CheckApi(SessionAuthenticator auth, Providers providers, CheckStore store, FastApiFallback legacy, JsonMapper json,
             @Value("${claimtrace.max-checks-per-hour}") int hourlyLimit) {
        this.auth = auth;
        this.providers = providers;
        this.store = store;
        this.legacy = legacy;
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
        var files = json.createArrayNode();
        String title;
        if ("url".equals(type)) {
            if (url.length() > 2048 || Providers.webHost(url) == null) {
                throw invalid("Enter a valid link.");
            }
            title = Providers.truncate(url.replaceFirst("^https?://", ""), 120);
        } else if ("text".equals(type)) {
            var sentFiles = body.path("files");
            if (!sentFiles.isMissingNode() && (!sentFiles.isArray() || sentFiles.size() > 3)) {
                throw invalid("Attach at most 3 files, each within the size limit.");
            }
            for (var file : sentFiles) {
                String content = file.path("text").asString("");
                if (!file.path("text").isString() || !file.path("name").isString()
                    || !file.path("size").canConvertToInt() || content.getBytes(StandardCharsets.UTF_8).length > 200 * 1024) {
                    throw invalid("Attach at most 3 files, each within the size limit.");
                }
                files.addObject().put("name", file.path("name").asString()).put("size", file.path("size").asInt()).put("text", content);
            }
            if (text.isEmpty() && files.isEmpty()) {
                throw invalid("Enter some text or attach a file.");
            }
            if (!Providers.truncate(body.path("text").asString(""), 5000).equals(body.path("text").asString(""))) {
                throw invalid("Text can be at most 5000 characters.");
            }
            String singleLine = String.join(" ", PassageText.words(text));
            title = singleLine.isEmpty() ? String.join(", ", files.valueStream().map(file -> file.path("name").asString()).toList())
                : Providers.truncate(singleLine, 80).equals(singleLine) ? singleLine : Providers.truncate(singleLine, 77) + "…";
        } else {
            throw invalid("Choose text or URL as the input type.");
        }

        var judgeNode = body.path("judgeIds");
        if (judgeNode.isMissingNode()) {
            judgeNode = body.path("judge_ids");
        }
        List<String> judges = judgeNode.isEmpty() ? providers.defaultJudges() : judgeNode.valueStream().map(JsonNode::asString).toList();
        if ((!judgeNode.isMissingNode() && !judgeNode.isNull() && !judgeNode.isArray())
            || judges.size() != 2 || new HashSet<>(judges).size() != 2 || judges.stream().anyMatch(id -> providers.judge(id) == null)) {
            throw invalid("Pick exactly 2 different judges.");
        }
        ensureConfigured();
        return ResponseEntity.accepted().body(store.create(user, type, title, "text".equals(type) ? text : null,
            "url".equals(type) ? url : null, files.isEmpty() ? NullNode.getInstance() : files, judges, hourlyLimit, providers));
    }

    @PostMapping("/api/check/{id}/review")
    ResponseEntity<Map<String, Boolean>> review(@PathVariable String id, HttpServletRequest request,
                                                 HttpServletResponse response) throws IOException {
        String user = auth.requireUser(request);
        if ("python".equals(store.owned(id, user, false).runner())) {
            legacy.forward(request, response);
            return null;
        }
        ensureConfigured();
        store.resume(id, user, json.readTree(request.getInputStream()));
        return ResponseEntity.accepted().body(Map.of("ok", true));
    }

    @PostMapping("/api/check/{id}/stop")
    ResponseEntity<Map<String, Boolean>> stop(@PathVariable String id, HttpServletRequest request, HttpServletResponse response) {
        String user = auth.requireUser(request);
        if ("python".equals(store.owned(id, user, false).runner())) {
            legacy.forward(request, response);
            return null;
        }
        store.stop(id, user);
        return ResponseEntity.accepted().body(Map.of("ok", true));
    }

    static ApiProblem invalid(String reason) {
        return new ApiProblem(HttpStatus.UNPROCESSABLE_CONTENT, reason);
    }

    private void ensureConfigured() {
        if (!providers.configured()) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, MISSING_KEYS);
        }
    }
}
