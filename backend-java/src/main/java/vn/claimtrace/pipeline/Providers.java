package vn.claimtrace.pipeline;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.util.Timeout;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import vn.claimtrace.account.ProviderKeys;
import vn.claimtrace.account.PublicEndpoint;
import vn.claimtrace.api.ApiProblem;
import vn.claimtrace.api.ApiInput;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.claimtrace.history.PassageText;

@Component
public class Providers {
    record Access(String owner, ProviderKeys.Config config) {}
    record Judge(String name, String model, boolean jsonMode) {}
    record Completion(JsonNode body, String model) {}
    record Page(String url, String title, String host, String text, String publishedAt) {}

    private final JsonMapper json;
    private final RestClient http;
    private final RestClient customHttp;
    private final CloseableHttpClient customTransport;
    private final ProviderKeys keys;
    private final String aiKey;
    private final String searchKey;
    private final String aiUrl;
    private final String searchUrl;
    private final Map<String, String> prompts;
    private final Map<String, Judge> judges;
    private final List<String> defaultJudges;
    private final List<String> trustedDomains;
    private final List<String> electionDomains;
    private final List<String> excludedDomains;
    private final List<String> ratedDomains;
    private static final java.util.regex.Pattern DATE_PATH = java.util.regex.Pattern.compile("(?<![0-9])(20[0-9]{2})[-/]([0-9]{2})[-/]([0-9]{2})(?![0-9])");
    final String extractionModel;
    final String researchModel;

    Providers(JsonMapper json, ProviderKeys keys, @Value("${claimtrace.openrouter-key}") String aiKey,
              @Value("${claimtrace.tavily-key}") String searchKey, @Value("${claimtrace.openrouter-url}") String aiUrl,
              @Value("${claimtrace.tavily-url}") String searchUrl, @Value("${claimtrace.extraction-model}") String extractionModel,
              @Value("${claimtrace.research-model}") String researchModel) throws IOException {
        this.json = json;
        this.keys = keys;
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
        var customConnections = PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(new PublicEndpoint())
            .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(5)).build()).build();
        customTransport = HttpClients.custom().setConnectionManager(customConnections)
            .disableRedirectHandling().disableAutomaticRetries().build();
        var customFactory = new HttpComponentsClientHttpRequestFactory(customTransport);
        customFactory.setReadTimeout(Duration.ofSeconds(45));
        customHttp = RestClient.builder().requestFactory(customFactory).build();

        String common = read("prompts/harness.md") + "\n" + read("prompts/guardrails.md");
        var loaded = new HashMap<String, String>();
        for (String name : List.of("extract", "review", "question", "judge", "research", "followup", "input_suggestions", "pie_chart", "bar_chart")) {
            String task = name.endsWith("_chart") ? read("prompts/charts/chart_rules.md") + "\n" + read("prompts/charts/" + name + ".md")
                : read("prompts/" + name + ".md");
            loaded.put(name, common + "\n" + task);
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
        var ratings = json.readTree(read("source_ratings.json")).path("sources");
        trustedDomains = ratings.properties().stream()
            .filter(entry -> "green".equals(entry.getValue().path("trust").asString()))
            .map(Map.Entry::getKey).sorted().toList();
        ratedDomains = ratings.properties().stream().map(Map.Entry::getKey)
            .sorted(java.util.Comparator.comparingInt(String::length)).toList();
        var excluded = new java.util.LinkedHashSet<>(List.of(
            "facebook.com", "instagram.com", "x.com", "twitter.com", "t.co", "tiktok.com", "youtube.com", "youtu.be",
            "reddit.com", "threads.net", "threads.com", "snapchat.com", "twitch.tv", "linkedin.com", "telegram.org", "t.me",
            "pinterest.com", "medium.com", "blogspot.com", "wordpress.com", "tmz.com", "pagesix.com", "radaronline.com",
            "mirror.co.uk", "dailystar.co.uk", "dailymail.co.uk", "the-sun.co.uk", "the-sun.com", "thesun.co.uk", "nypost.com"));
        ratings.properties().stream().filter(entry -> "red".equals(entry.getValue().path("trust").asString()))
            .map(Map.Entry::getKey).forEach(excluded::add);
        excludedDomains = List.copyOf(excluded);
        electionDomains = json.readTree(read("chart_sources.json")).path("elections").valueStream().map(JsonNode::asString).toList();
    }

    private static String read(String path) throws IOException {
        var resource = new ClassPathResource(path);
        return resource.getContentAsString(StandardCharsets.UTF_8).replaceFirst("(?s)^<!--.*?-->\\n", "");
    }

    boolean configured() {
        return !aiKey.isBlank() && !searchKey.isBlank();
    }

    String modelName(String id) {
        return judges.values().stream().filter(judge -> judge.model().equals(id)).map(Judge::name).findFirst().orElse(id);
    }

    @PreDestroy
    void close() throws IOException {
        customTransport.close();
    }

    public boolean knownJudge(String id) {
        return id != null && judges.containsKey(id);
    }

    boolean hasTavily() {
        return !searchKey.isBlank();
    }

    Access access(String owner, JsonNode config) {
        return new Access(owner, ProviderKeys.Config.from(config));
    }

    boolean isConfigured(Access access) {
        if (access.config() == null) {
            return !aiKey.isBlank();
        }
        PublicEndpoint.validate(access.config().baseUrl());
        keys.require(access.owner(), access.config());
        return true;
    }

    String extractionModel(Access access) {
        return access.config() == null ? extractionModel : access.config().model();
    }

    List<String> defaultJudges(Access access) {
        return access.config() == null ? defaultJudges : List.of("custom-judge-1", "custom-judge-2");
    }

    Judge judge(Access access, String id) {
        if (access.config() == null) {
            return judges.get(id);
        }
        return switch (id) {
            case "custom-judge-1" -> new Judge(access.config().judgeModels().get(0), access.config().judgeModels().get(0),
                access.config().supportsJsonMode());
            case "custom-judge-2" -> new Judge(access.config().judgeModels().get(1), access.config().judgeModels().get(1),
                access.config().supportsJsonMode());
            case "custom-model" -> new Judge(access.config().model(), access.config().model(), access.config().supportsJsonMode());
            default -> null;
        };
    }

    Completion complete(Access access, String model, boolean jsonMode, String task, String input) {
        return complete(access, model, jsonMode, task, input, null, 0);
    }

    Completion complete(Access access, String model, boolean jsonMode, String task, String input,
                        Function<JsonNode, JsonNode> searchTool, int toolBudget) {
        var body = new HashMap<String, Object>();
        body.put("model", model);
        body.put("stream", false);
        body.put("temperature", 0);
        var messages = json.createArrayNode();
        messages.addObject().put("role", "system").put("content", prompts.get(task)
            + "\nReturn one JSON object using the named fields.");
        messages.addObject().put("role", "user").put("content",
            "Today's date: " + LocalDate.now(java.time.ZoneOffset.UTC) + "\n\n" + input);
        body.put("messages", messages);
        if (jsonMode && (access.config() == null || access.config().supportsJsonMode())) {
            body.put("response_format", Map.of("type", "json_object"));
        }
        String toolName = "research".equals(task) ? "search_sources" : "search_web";
        if (searchTool != null && toolBudget > 0) {
            body.put("tools", List.of(Map.of("type", "function", "function", Map.of(
                "name", toolName, "description", "Find source passages for a question using Tavily.",
                "parameters", Map.of("type", "object", "properties", Map.of(
                    "query", Map.of("type", "string"),
                    "election_results_only", Map.of("type", "boolean"),
                    "data_tables_only", Map.of("type", "boolean"),
                    "advanced", Map.of("type", "boolean")), "required", List.of("query"))))));
        }
        String url = access.config() == null ? aiUrl : access.config().baseUrl();
        String key = access.config() == null ? aiKey : keys.require(access.owner(), access.config());
        if (key.isBlank()) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "The server is missing its API keys.");
        }
        RestClient client = access.config() == null ? http : customHttp;
        int searches = 0;
        while (true) {
            JsonNode result = post(client, url + "/chat/completions", key, body);
            var message = result.path("choices").path(0).path("message");
            var calls = message.path("tool_calls");
            if (searchTool == null || calls.isEmpty()) {
                String text = message.path("content").asString("").strip();
                var output = json.readTree(text.replaceFirst("(?s)^```(?:json)?\\s*(.*?)\\s*```$", "$1"));
                if (!output.isObject()) {
                    throw new IllegalArgumentException("Expected a JSON object from the model.");
                }
                return new Completion(output, result.path("model").asString(model));
            }
            if (!calls.isArray() || calls.size() > 3 || searches + calls.size() > toolBudget) {
                throw new IllegalArgumentException("The model exceeded the web-search limit.");
            }
            var response = messages.addObject().put("role", "assistant");
            response.set("content", message.get("content"));
            response.set("tool_calls", calls);
            for (var call : calls) {
                var function = call.path("function");
                if (!toolName.equals(function.path("name").asString()) || !call.path("id").isString()) {
                    throw new IllegalArgumentException("Unexpected model tool.");
                }
                var arguments = json.readTree(function.path("arguments").asString(""));
                messages.addObject().put("role", "tool").put("tool_call_id", call.path("id").asString())
                    .put("content", searchTool.apply(arguments).toString());
                searches++;
            }
            if (searches == toolBudget) {
                body.put("tool_choice", "none");
            }
        }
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

    List<Page> followupSearch(JsonNode args, JsonNode settings) {
        if (!hasTavily()) {
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "Follow-up search is unavailable.");
        }
        String query = args.path("query").asString("").strip();
        if (query.isEmpty()) {
            throw new IllegalArgumentException("A search query is required.");
        }
        var searchSettings = json.createObjectNode();
        if (args.path("advanced").asBoolean()) {
            searchSettings.put("search_depth", "advanced");
        }
        List<String> blocked = settings.path("blocked_domains").valueStream().map(JsonNode::asString).toList();
        List<String> domains = args.path("election_results_only").asBoolean() ? electionDomains : trustedDomains;
        return searchFor(query, searchSettings, null, blocked, domains, 2);
    }

    private List<Page> searchFor(String query, JsonNode settings, String language, List<String> blocked,
                                 List<String> domains, int limit) {
        var body = new HashMap<String, Object>();
        body.put("query", ApiInput.truncate(query, 400));
        body.put("search_depth", "advanced".equals(settings.path("search_depth").asString()) ? "advanced" : "basic");
        body.put("include_raw_content", "markdown");
        body.put("max_results", Math.min(20, limit * 2));
        if (!domains.isEmpty()) {
            // Tavily limits the include list to 300 domains per request.
            body.put("include_domains", domains.stream().limit(300).toList());
        }
        var exclusions = new java.util.LinkedHashSet<>(excludedDomains);
        exclusions.addAll(blocked);
        body.put("exclude_domains", List.copyOf(exclusions));
        if (Set.of("vi", "en").contains(language == null ? "" : language)) {
            body.put("language", language);
        }
        var results = post(http, searchUrl + "/search", searchKey, body).path("results");
        var pages = new ArrayList<Page>();
        for (JsonNode result : results) {
            Page page = page(result, result.path("title").asString(""));
            if (page != null && !inDomains(webHost(page.url()), exclusions) && (domains.isEmpty() || inDomains(webHost(page.url()), domains))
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
        var results = post(http, searchUrl + "/extract", searchKey, Map.of("urls", List.of(url), "format", "markdown")).path("results");
        Page page = page(results.path(0), "");
        if (page == null) {
            throw new IllegalArgumentException("No article text could be read from this page.");
        }
        return page;
    }

    private Page page(JsonNode source, String title) {
        String url = source.path("url").asString("");
        String host = webHost(url);
        String text = PassageText.clean(ApiInput.truncate(source.path("raw_content").asString(""), 120_000));
        if (host == null || text.isBlank()) {
            return null;
        }
        String publisher = ratedDomains.stream().filter(domain -> host.equals(domain) || host.endsWith("." + domain)).findFirst().orElse(host);
        return new Page(url, title.isBlank() ? publisher : title, publisher, text, dateFromUrl(url));
    }

    static String sourceKey(String url) {
        String host = webHost(url);
        if (host == null) {
            return null;
        }
        var uri = URI.create(url);
        String path = uri.normalize().getPath().replaceFirst("/+$", "");
        String query = uri.getRawQuery() == null ? "" : String.join("&", java.util.Arrays.stream(uri.getRawQuery().split("&"))
            .filter(pair -> {
                String key = pair.split("=", 2)[0].toLowerCase(Locale.ROOT);
                return !key.startsWith("utm_") && !Set.of("fbclid", "gclid").contains(key);
            }).sorted().toList());
        return host + path + (query.isEmpty() ? "" : "?" + query);
    }

    private static String dateFromUrl(String url) {
        var match = DATE_PATH.matcher(URI.create(url).getPath());
        if (match.find()) {
            String date = match.group(1) + "-" + match.group(2) + "-" + match.group(3);
            try {
                return LocalDate.parse(date).toString();
            } catch (java.time.format.DateTimeParseException invalid) {
                return null;
            }
        }
        return null;
    }

    private JsonNode post(RestClient client, String url, String token, Map<String, ?> body) {
        byte[] payload = json.writeValueAsBytes(body);
        var result = client.post().uri(url).headers(headers -> headers.setBearerAuth(token))
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).contentLength(payload.length)
            .body(payload).retrieve().body(JsonNode.class);
        if (result == null) {
            throw new IllegalArgumentException("The provider returned an empty response.");
        }
        return result;
    }

    static String tagged(String tag, String value) {
        return tagged(tag, value, "");
    }

    static String tagged(String tag, String value, String attributes) {
        return "<" + tag + attributes + ">\n" + value.replace("</" + tag, "< /" + tag) + "\n</" + tag + ">";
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

    private static boolean inDomains(String host, Collection<String> domains) {
        return domains.stream().anyMatch(domain -> host.equals(domain) || host.endsWith("." + domain));
    }
}
