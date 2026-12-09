package vn.claimtrace.api;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.NullNode;

public final class ApiInput {
    private ApiInput() {}

    public static ApiProblem invalid(String detail) {
        return new ApiProblem(HttpStatus.UNPROCESSABLE_CONTENT, detail);
    }

    public static JsonNode field(JsonNode data, String camel, String snake) {
        return data.has(camel) ? data.path(camel) : data.path(snake);
    }

    public static String text(JsonNode node, int max, String detail) {
        if (!node.isString()) {
            throw invalid(detail);
        }
        String value = node.asString();
        if (length(value) > max) {
            throw invalid(detail);
        }
        return value;
    }

    public static int length(String value) {
        return value.codePointCount(0, value.length());
    }

    public static String truncate(String value, int max) {
        return length(value) <= max ? value : value.substring(0, value.offsetByCodePoints(0, max));
    }

    public static String id(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    public static ArrayNode files(JsonNode body, JsonMapper json) {
        String error = "Attach at most 3 files, each within the size limit.";
        var incoming = body.path("files");
        if (!incoming.isMissingNode() && (!incoming.isArray() || incoming.size() > 3)) {
            throw invalid(error);
        }
        var files = json.createArrayNode();
        for (var item : incoming) {
            String name = text(item.path("name"), Integer.MAX_VALUE, error);
            String data = text(item.path("text"), Integer.MAX_VALUE, error);
            if (!item.path("size").isIntegralNumber() || !item.path("size").canConvertToLong()
                || data.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 200 * 1024) {
                throw invalid(error);
            }
            files.addObject().put("name", name).put("size", item.path("size").asLong()).put("text", data);
        }
        return files;
    }

    public static List<String> strings(JsonNode values, String detail) {
        if (!values.isArray() || values.valueStream().anyMatch(value -> !value.isString())) {
            throw invalid(detail);
        }
        return values.valueStream().map(JsonNode::asString).toList();
    }

    public static JsonNode readNullable(JsonMapper json, String data) {
        return data == null ? NullNode.getInstance() : json.readTree(data);
    }
}
