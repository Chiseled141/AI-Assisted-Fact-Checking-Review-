package vn.claimtrace.account;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.claimtrace.api.ApiInput;
import vn.claimtrace.api.ApiProblem;

@Component
public class ProviderKeys {
    public static final String REQUIRED = "Re-enter your custom API key in Settings to use this endpoint.";
    private static final String MODELS = "Enter two different judge model IDs.";
    private static final long TTL = Duration.ofDays(30).toNanos();
    private final ConcurrentHashMap<String, Key> keys = new ConcurrentHashMap<>();

    public record Config(String baseUrl, String model, List<String> judgeModels, boolean supportsJsonMode) {
        public static Config from(JsonNode node) {
            if (node.isNull() || node.isMissingNode()) {
                return null;
            }
            String endpoint = ApiInput.text(ApiInput.field(node, "baseUrl", "base_url"), 500, PublicEndpoint.INVALID)
                .strip().replaceFirst("/+$", "");
            List<String> judges = ApiInput.strings(ApiInput.field(node, "judgeModels", "judge_models"), MODELS)
                .stream().map(String::strip).toList();
            String model = ApiInput.text(node.path("model"), 200, "Enter an endpoint and model ID.").strip();
            if (model.isEmpty() || model.chars().anyMatch(c -> c < 32)) {
                throw ApiInput.invalid("Enter an endpoint and model ID.");
            }
            if (judges.size() != 2 || judges.get(0).equals(judges.get(1)) || judges.stream().anyMatch(
                value -> value.isEmpty() || ApiInput.length(value) > 200 || value.chars().anyMatch(c -> c < 32))) {
                throw ApiInput.invalid(MODELS);
            }
            return new Config(endpoint, model, judges, ApiInput.field(node, "supportsJsonMode", "supports_json_mode").asBoolean(true));
        }

        JsonNode stored(JsonMapper json) {
            var node = json.createObjectNode().put("base_url", baseUrl).put("model", model)
                .put("supports_json_mode", supportsJsonMode);
            node.set("judge_models", json.valueToTree(judgeModels));
            return node;
        }
    }

    private record Key(String url, String token, long storedAt) {}

    public String find(String owner, String url) {
        var key = keys.computeIfPresent(owner, (id, saved) -> expired(saved) ? null : saved);
        return key != null && key.url().equals(url) ? key.token() : null;
    }

    public String require(String owner, Config config) {
        String key = find(owner, config.baseUrl());
        if (key == null) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, REQUIRED);
        }
        return key;
    }

    void store(String owner, Config config, String token) {
        keys.entrySet().removeIf(entry -> expired(entry.getValue()));
        keys.put(owner, new Key(config.baseUrl(), token, System.nanoTime()));
    }

    void forget(String owner) {
        keys.remove(owner);
    }

    private static boolean expired(Key key) {
        return System.nanoTime() - key.storedAt() >= TTL;
    }
}
