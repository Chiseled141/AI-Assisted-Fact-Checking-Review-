package vn.claimtrace.pipeline;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.claimtrace.history.PassageText;

@Component
class Providers {
    record Judge(String name, String model, boolean jsonMode) {}
    record Completion(JsonNode body, String model) {}
    record Page(String url, String title, String host, String text) {}

    private final JsonMapper json;
    private final RestClient http;
    private final String aiKey;
    private final String searchKey;
    private final String aiUrl;
    private final String searchUrl;
    private final Map<String, String> prompts;
    private final Map<String, Judge> judges;
    private final List<String> defaultJudges;
    private final List<String> trustedDomains;
    final String extractionModel;
    final String researchModel;

    Providers(JsonMapper json, @Value("${claimtrace.openrouter-key}") String aiKey,
              @Value("${claimtrace.tavily-key}") String searchKey, @Value("${claimtrace.openrouter-url}") String aiUrl,
              @Value("${claimtrace.tavily-url}") String searchUrl, @Value("${claimtrace.extraction-model}") String extractionModel,
              @Value("${claimtrace.research-model}") String researchModel) throws IOException {
        this.json = json;
        this.aiKey = aiKey;
        this.searchKey = searchKey;
        this.aiUrl = aiUrl.replaceAll("/+$", "");
        this.searchUrl = searchUrl.replaceAll("/+$", "");
        this.extractionModel = extractionModel;
        this.researchModel = researchModel;

        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(45));
        http = RestClient.builder().requestFactory(factory).build();

        String common = read("prompts/harness.md") + "\n" + read("prompts/guardrails.md");
        var loaded = new HashMap<String, String>();
        for (String name : List.of("extract", "review", "question", "judge")) {
            loaded.put(name, common + "\n" + read("prompts/" + name + ".md"));
        }
        prompts = Map.copyOf(loaded);
        var judgeConfig = json.readTree(read("judges.json"));
        var options = new HashMap<String, Judge>();
        judgeConfig.path("options").properties().forEach(entry -> {
            var value = entry.getValue();
            options.put(entry.getKey(), new Judge(value.path("name").asString(), value.path("model").asString(),
                value.path("supports_json_mode").asBoolean(true)));
        });
        judges = Map.copyOf(options);
        defaultJudges = judgeConfig.path("default").valueStream().map(JsonNode::asString).toList();
        trustedDomains = json.readTree(read("source_ratings.json")).path("sources").properties().stream()
            .filter(entry -> "green".equals(entry.getValue().path("trust").asString()))
            .map(Map.Entry::getKey).sorted().limit(300).toList();
    }

    private static String read(String path) throws IOException {
        var resource = new ClassPathResource(path);
        return resource.getContentAsString(StandardCharsets.UTF_8).replaceFirst("(?s)^<!--.*?-->\\n", "");
    }

    boolean configured() {
        return !aiKey.isBlank() && !searchKey.isBlank();
    }

    List<String> defaultJudges() {
        return defaultJudges;
    }

    Judge judge(String id) {
        return judges.get(id);
    }

    String modelName(String id) {
        return judges.values().stream().filter(judge -> judge.model().equals(id)).map(Judge::name).findFirst().orElse(id);
    }

    Completion complete(String model, boolean jsonMode, String task, String input) {
        var body = new HashMap<String, Object>();
        body.put("model", model);
        body.put("stream", false);
        body.put("temperature", 0);
        body.put("messages", List.of(
            Map.of("role", "system", "content", prompts.get(task) + "\nReturn one JSON object using the named fields."),
            Map.of("role", "user", "content", "Today's date: " + LocalDate.now(java.time.ZoneOffset.UTC) + "\n\n" + input)
        ));
        if (jsonMode) {
            body.put("response_format", Map.of("type", "json_object"));
        }
        JsonNode result = post(aiUrl + "/chat/completions", aiKey, body);
        String text = result.path("choices").path(0).path("message").path("content").asString("").strip();
        var output = json.readTree(text.replaceFirst("(?s)^```(?:json)?\\s*(.*?)\\s*```$", "$1"));
        if (!output.isObject()) {
            throw new IllegalArgumentException("Expected a JSON object from the model.");
        }
        return new Completion(output, result.path("model").asString(model));
    }

    List<Page> search(String query, JsonNode settings, String language) {
        int limit = Math.clamp(settings.path("sources_per_claim").asInt(5), 1, 8);
        List<String> blocked = settings.path("blocked_domains").valueStream().map(JsonNode::asString).toList();
        List<Page> pages = searchFor(query, settings, language, blocked, trustedDomains, limit);
        if (pages.isEmpty() && settings.path("search_outside_list").asBoolean(true)) {
            return searchFor(query, settings, language, blocked, List.of(), limit);
        }
        return pages;
    }

    private List<Page> searchFor(String query, JsonNode settings, String language, List<String> blocked,
                                 List<String> domains, int limit) {
        var body = new HashMap<String, Object>();
        body.put("query", truncate(query, 400));
        body.put("search_depth", "advanced".equals(settings.path("search_depth").asString()) ? "advanced" : "basic");
        body.put("include_raw_content", "markdown");
        body.put("max_results", Math.min(20, limit * 2));
        if (!domains.isEmpty()) {
            body.put("include_domains", domains);
        }
        if (!blocked.isEmpty()) {
            body.put("exclude_domains", blocked);
        }
        if (Set.of("vi", "en").contains(language == null ? "" : language)) {
            body.put("language", language);
        }
        var results = post(searchUrl + "/search", searchKey, body).path("results");
        var pages = new ArrayList<Page>();
        for (JsonNode result : results) {
            Page page = page(result, result.path("title").asString(""));
            if (page != null && !inDomains(page.host(), blocked) && (domains.isEmpty() || inDomains(page.host(), domains))
                && pages.stream().noneMatch(existing -> existing.host().equals(page.host()))) {
                pages.add(page);
                if (pages.size() == limit) {
                    break;
                }
            }
        }
        return pages;
    }

    Page extractUrl(String url) {
        var results = post(searchUrl + "/extract", searchKey, Map.of("urls", List.of(url), "format", "markdown")).path("results");
        Page page = page(results.path(0), "");
        if (page == null) {
            throw new IllegalArgumentException("No article text could be read from this page.");
        }
        return page;
    }

    private Page page(JsonNode source, String title) {
        String url = source.path("url").asString("");
        String host = webHost(url);
        String text = PassageText.clean(truncate(source.path("raw_content").asString(""), 120_000));
        return host == null || text.isBlank() ? null : new Page(url, title.isBlank() ? host : title, host, text);
    }

    private JsonNode post(String url, String token, Map<String, ?> body) {
        byte[] payload = json.writeValueAsBytes(body);
        var result = http.post().uri(url).headers(headers -> headers.setBearerAuth(token))
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).contentLength(payload.length)
            .body(payload).retrieve().body(JsonNode.class);
        if (result == null) {
            throw new IllegalArgumentException("The provider returned an empty response.");
        }
        return result;
    }

    static String truncate(String text, int codePoints) {
        return text.codePointCount(0, text.length()) <= codePoints ? text : text.substring(0, text.offsetByCodePoints(0, codePoints));
    }

    static String webHost(String url) {
        try {
            var uri = URI.create(url);
            String host = uri.getHost();
            if (host == null || uri.getUserInfo() != null || !Set.of("http", "https").contains(uri.getScheme())
                || !Set.of(-1, 80, 443).contains(uri.getPort())) {
                return null;
            }
            String normalized = host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "").replaceFirst("\\.$", "");
            return normalized.matches(".*\\.[a-z][a-z0-9-]*$") ? normalized : null;
        } catch (IllegalArgumentException | NullPointerException invalid) {
            return null;
        }
    }

    private static boolean inDomains(String host, List<String> domains) {
        return domains.stream().anyMatch(domain -> host.equals(domain) || host.endsWith("." + domain));
    }
}
