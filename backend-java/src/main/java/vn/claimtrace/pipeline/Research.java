package vn.claimtrace.pipeline;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

import org.springframework.stereotype.Component;
import vn.claimtrace.api.ApiInput;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

@Component
class Research {
    private final Providers providers;
    private final JsonMapper json;
    private final CheckStore store;

    Research(Providers providers, JsonMapper json, CheckStore store) {
        this.providers = providers;
        this.json = json;
        this.store = store;
    }

    List<Providers.Page> find(CheckStore.Job job, JsonNode claim, String query) {
        String submitted = Providers.sourceKey(job.url());
        var initial = otherSources(providers.search(query, job.options(), job.language()), submitted);
        var found = new LinkedHashMap<String, Providers.Page>();
        initial.forEach(page -> found.put(page.url(), page));
        var blocks = new ArrayList<>(List.of(
            Providers.tagged("input", claim.path("text").asString()),
            Providers.tagged("suggested_query", query),
            Providers.tagged("period", claim.path("event_date").asString(claim.path("time_context").asString(""))),
            Providers.tagged("results", describe(initial).toString())
        ));
        if (job.instructions() != null && !job.instructions().isBlank()) {
            blocks.add(Providers.tagged("reader_guidance", job.instructions()));
        }
        String prompt = String.join("\n\n", blocks) + "\n\n";
        int budget = Math.clamp(job.options().path("searches_per_claim").asInt(5), 1, 5) - 1;
        try {
            var result = providers.complete(job.access(), job.researchModel(), true, "research", prompt, args -> {
                store.live(job, "retrieving");
                String refined = args.path("query").asString("").strip();
                if (refined.isEmpty()) {
                    return json.createArrayNode();
                }
                var options = json.createObjectNode();
                if (job.options().isObject()) {
                    job.options().properties().forEach(item -> options.set(item.getKey(), item.getValue()));
                }
                if (args.path("advanced").asBoolean()) {
                    options.put("search_depth", "advanced");
                }
                var pages = otherSources(providers.search(refined, options, job.language()), submitted);
                pages.forEach(page -> found.putIfAbsent(page.url(), page));
                return describe(pages);
            }, budget);
            if (!result.body().path("urls").isArray()) {
                return initial;
            }
            int target = Math.clamp(job.options().path("sources_per_claim").asInt(5), 1, 8);
            var selected = new ArrayList<Providers.Page>();
            var publishers = new HashSet<String>();
            for (var value : result.body().path("urls")) {
                var page = found.get(value.asString(""));
                if (page != null && publishers.add(page.host())) {
                    selected.add(page);
                    if (selected.size() == target) {
                        break;
                    }
                }
            }
            return selected;
        } catch (CheckStore.Ended finished) {
            throw finished;
        } catch (RuntimeException offline) {
            return initial;
        }
    }

    private static List<Providers.Page> otherSources(List<Providers.Page> pages, String original) {
        return original == null ? pages : pages.stream().filter(page -> !original.equals(Providers.sourceKey(page.url()))).toList();
    }

    private ArrayNode describe(List<Providers.Page> pages) {
        var result = json.createArrayNode();
        for (var page : pages) {
            result.addObject().put("url", page.url()).put("title", page.title()).put("publisher", page.host())
                .put("publishedAt", page.publishedAt()).put("excerpt", ApiInput.truncate(page.text(), 1800));
        }
        return result;
    }
}
