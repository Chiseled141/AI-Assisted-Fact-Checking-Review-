package vn.claimtrace.account;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.api.ApiInput;

final class AccountOptions {
    private static final Map<String, String> FIELDS = Map.of(
        "sourcesPerClaim", "sources_per_claim", "searchesPerClaim", "searches_per_claim",
        "searchOutsideList", "search_outside_list", "searchDepth", "search_depth",
        "claimsPerCheck", "claims_per_check", "blockedDomains", "blocked_domains"
    );

    private AccountOptions() {}

    static ObjectNode publicOptions(JsonNode stored, JsonMapper json) {
        var result = json.createObjectNode();
        FIELDS.forEach((camel, snake) -> {
            var value = ApiInput.field(stored, camel, snake);
            result.set(camel, value.isMissingNode() ? null : value);
        });
        return result;
    }

    static ObjectNode normalize(JsonNode input, JsonMapper json) {
        var result = json.createObjectNode();
        intRange(input, result, "sourcesPerClaim", 8);
        intRange(input, result, "searchesPerClaim", 5);
        intRange(input, result, "claimsPerCheck", 5);
        var outside = ApiInput.field(input, "searchOutsideList", "search_outside_list");
        if (!outside.isMissingNode() && !outside.isNull()) {
            if (!outside.isBoolean()) {
                throw ApiInput.invalid("Choose whether to search outside the source list.");
            }
            result.set("search_outside_list", outside);
        }
        var depth = ApiInput.field(input, "searchDepth", "search_depth");
        if (!depth.isMissingNode() && !depth.isNull()) {
            String value = depth.asString("");
            if ("advanced".equals(value)) {
                result.put("search_depth", value);
            } else if (!"basic".equals(value)) {
                throw ApiInput.invalid("Choose a valid search depth.");
            }
        }
        var blocked = ApiInput.field(input, "blockedDomains", "blocked_domains");
        if (!blocked.isMissingNode() && !blocked.isNull()) {
            var entries = ApiInput.strings(blocked, "Enter website addresses to block.");
            if (entries.size() > 20) {
                throw ApiInput.invalid("Block at most 20 websites.");
            }
            var hosts = new LinkedHashSet<String>();
            for (String entry : entries) {
                String host = entry.strip().toLowerCase(Locale.ROOT).replaceFirst("^.*://", "")
                    .split("/", 2)[0].replaceFirst("^www\\.", "").replaceFirst("\\.+$", "");
                if (!host.matches("(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,24}")) {
                    throw ApiInput.invalid("“" + ApiInput.truncate(entry.strip(), 60) + "” is not a website address.");
                }
                hosts.add(host);
            }
            if (!hosts.isEmpty()) {
                result.set("blocked_domains", json.valueToTree(hosts));
            }
        }
        return result;
    }

    private static void intRange(JsonNode source, ObjectNode target, String field, int max) {
        String dbField = FIELDS.get(field);
        var value = ApiInput.field(source, field, dbField);
        if (!value.isMissingNode() && !value.isNull()) {
            if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 1 || value.asInt() > max) {
                throw ApiInput.invalid("Enter a search limit from 1 to " + max + ".");
            }
            target.set(dbField, value);
        }
    }
}
