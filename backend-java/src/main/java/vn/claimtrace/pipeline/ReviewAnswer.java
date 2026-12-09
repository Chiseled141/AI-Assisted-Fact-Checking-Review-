package vn.claimtrace.pipeline;

import java.util.HashSet;
import java.util.Set;

import vn.claimtrace.api.ApiInput;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

final class ReviewAnswer {
    private ReviewAnswer() {}

    static ObjectNode validate(JsonNode review, JsonNode input, JsonMapper json) {
        if (!input.isObject()) {
            throw ApiInput.invalid("Enter a valid answer.");
        }
        var result = json.createObjectNode();
        boolean choose = review.path("choose").asBoolean();
        int count = review.path("claims").size();
        Set<Integer> selected = new HashSet<>();
        var single = input.path("claim");
        if (single.isIntegralNumber() && choose && single.asInt() >= 1 && single.asInt() <= count) {
            selected.add(single.asInt());
            result.set("claim", single);
        } else if (!single.isMissingNode() && !single.isNull()) {
            throw ApiInput.invalid("That claim is no longer available.");
        }

        var selection = input.path("selectedClaims");
        if (!selection.isMissingNode() && !selection.isNull()) {
            if (!choose || !selected.isEmpty() || !selection.isArray() || selection.isEmpty()) {
                throw ApiInput.invalid("That claim is no longer available.");
            }
            for (var value : selection) {
                if (!value.isIntegralNumber() || value.asInt() < 1 || value.asInt() > count || !selected.add(value.asInt())) {
                    throw ApiInput.invalid("That claim is no longer available.");
                }
            }
            result.set("selected_claims", json.valueToTree(selected.stream().sorted().toList()));
        }

        var answers = input.path("answers");
        if ((!answers.isMissingNode() && !answers.isArray()) || answers.size() > 5) {
            throw ApiInput.invalid("That question is no longer available.");
        }
        var typed = input.path("typedClaim");
        if (!typed.isMissingNode() && !typed.isNull()) {
            String text = typed.asString("").strip();
            if (!typed.isString() || !choose || text.isEmpty() || !selected.isEmpty() || !answers.isEmpty()
                || !ApiInput.truncate(text, 300).equals(text)) {
                throw ApiInput.invalid("That claim is no longer available.");
            }
            result.put("typed_claim", text);
        }

        Set<Integer> asked = new HashSet<>();
        review.path("questions").forEach(question -> asked.add(question.path("claim").asInt()));
        var replies = result.putArray("answers");
        for (var value : answers) {
            int position = value.path("claim").asInt();
            var reply = value.path("answer");
            if (!value.path("claim").isIntegralNumber() || !asked.remove(position)
                || (!selected.isEmpty() && !selected.contains(position))
                || (!reply.isString() && !reply.isNull() && !reply.isMissingNode())) {
                throw ApiInput.invalid("That question is no longer available.");
            }
            String text = reply.asString("").strip();
            if (!ApiInput.truncate(text, 300).equals(text)) {
                throw ApiInput.invalid("That question is no longer available.");
            }
            replies.addObject().put("claim", position).put("answer", text.isEmpty() ? null : text);
        }
        return result;
    }
}
