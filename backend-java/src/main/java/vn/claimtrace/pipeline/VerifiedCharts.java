package vn.claimtrace.pipeline;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;
import vn.claimtrace.api.ApiInput;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import vn.claimtrace.history.PassageText;

@Component
class VerifiedCharts {
    enum Kind {
        PIE("pie_chart", "breakdown", "reading_pie"),
        BAR("bar_chart", "comparison", "reading_bar");

        final String column;
        final String responseKey;
        final String progress;

        Kind(String column, String responseKey, String progress) {
            this.column = column;
            this.responseKey = responseKey;
            this.progress = progress;
        }
    }

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal MAX = BigDecimal.TEN.pow(15);
    private static final Pattern COUNT = Pattern.compile("(?:[0-9]{1,3}(?:([.,])[0-9]{3})(?:\\1[0-9]{3})*|[0-9]+)");
    private static final Pattern PERCENT = Pattern.compile("([0-9]+(?:[.,][0-9]+)?)(?: *%| (?:percent|per cent|phần trăm))",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final String COUNT_SUFFIX = "(?!\\s*(?:%|percent\\b|per cent\\b|phần trăm\\b|thousand\\b|million\\b|"
        + "billion\\b|nghìn\\b|ngàn\\b|triệu\\b|tỷ\\b))";

    private final Providers providers;
    private final JsonMapper json;

    VerifiedCharts(Providers providers, JsonMapper json) {
        this.providers = providers;
        this.json = json;
    }

    record ChartReply(ObjectNode chart, String model) {}

    ChartReply build(Kind kind, CheckStore.Job job, JsonNode claim, List<Providers.Page> pages) {
        var prompt = new StringBuilder(CheckChat.input("input", claim.path("text").asString()));
        var read = new java.util.ArrayList<String>();
        for (int i = 0; i < pages.size(); i++) {
            String passage = ApiInput.truncate(pages.get(i).text(), 9500);
            read.add(passage);
            prompt.append("<passage evidence_id=\"E").append(i + 1).append("\">\n")
                .append(passage.replace("</passage", "< /passage")).append("\n</passage>\n\n");
        }
        var reply = providers.complete(job.access(), job.researchModel(), true, kind.column, prompt.toString());
        var report = reply.body().path(kind.responseKey);
        String id = report.path("evidence_id").asString("");
        if (!id.matches("E[1-8]")) {
            return new ChartReply(null, reply.model());
        }
        int index = id.charAt(1) - '1';
        if (index >= pages.size()) {
            return new ChartReply(null, reply.model());
        }
        var source = pages.get(index);
        var evidence = new PageText(quoteText(source.text()), quoteText(read.get(index)));
        var chart = kind == Kind.PIE ? pie(report, evidence) : bar(report, evidence);
        if (chart != null) {
            chart.put("publisher", source.host()).put("url", source.url());
        }
        return new ChartReply(chart, reply.model());
    }

    private record PageText(String source, String passage) {
        boolean includes(String quote) {
            String normalized = quoteText(quote);
            return !normalized.isEmpty() && source.contains(normalized) && passage.contains(normalized);
        }
    }

    private ObjectNode pie(JsonNode report, PageText evidence) {
        String title = report.path("title").asString("").strip();
        String unit = report.path("unit").asString("");
        boolean percent = "percent".equals(unit);
        if (title.isEmpty() || (!percent && !"count".equals(unit))) {
            return null;
        }
        BigDecimal total = percent ? HUNDRED : pieValue(report.path("total"), evidence, false);
        var parts = report.path("parts");
        if (total == null || total.signum() <= 0 || total.compareTo(MAX) > 0 || !parts.isArray() || parts.isEmpty() || parts.size() > 8) {
            return null;
        }
        BigDecimal sum = BigDecimal.ZERO;
        var chart = json.createObjectNode().put("title", title).put("unit", unit);
        var values = chart.putArray("parts");
        Set<String> names = new HashSet<>();
        for (var part : parts) {
            String name = normalize(part.path("name").asString(""));
            BigDecimal value = pieValue(part, evidence, percent);
            if (!names.add(name.toLowerCase(Locale.ROOT)) || name.isEmpty() || !word(name, normalize(part.path("quote").asString("")))
                || value == null || value.signum() <= 0 || value.compareTo(total) >= 0) {
                return null;
            }
            values.addObject().put("name", name).put("value", value);
            sum = sum.add(value);
        }
        if (report.path("remainder").asBoolean(false)) {
            if (!percent || parts.size() != 1 || names.contains("remaining share")) {
                return null;
            }
            chart.put("derivedRemainder", true);
            values.addObject().put("name", "Remaining share").put("value", total.subtract(sum));
        } else if (parts.size() < 2 || total.compareTo(sum) != 0) {
            return null;
        }
        return chart;
    }

    private static BigDecimal pieValue(JsonNode item, PageText evidence, boolean percent) {
        String figure = normalize(item.path("figure").asString(""));
        String quote = normalize(item.path("quote").asString(""));
        var number = (percent ? PERCENT : COUNT).matcher(figure);
        String prefix = percent ? "(?<![\\w−-])(?<!\\d[.,])" : "(?<![\\w−-])(?<!\\d[., ])";
        String suffix = percent ? "" : COUNT_SUFFIX;
        if (figure.length() > 32 || !number.matches() || !evidence.includes(quote)
            || !Pattern.compile(prefix + Pattern.quote(figure) + "(?!\\w|[., ]\\d)" + suffix,
                Pattern.UNICODE_CHARACTER_CLASS | Pattern.CASE_INSENSITIVE).matcher(quote).find()) {
            return null;
        }
        return new BigDecimal(percent ? number.group(1).replace(',', '.') : figure.replaceAll("[., ]", ""));
    }

    private ObjectNode bar(JsonNode report, PageText evidence) {
        String title = report.path("title").asString("").strip();
        String unit = normalize(report.path("unit").asString(""));
        String unitQuote = normalize(report.path("unit_quote").asString(""));
        String decimal = report.path("decimal_separator").asString("");
        var points = report.path("points");
        if (title.isEmpty() || unit.isEmpty() || !evidence.includes(unitQuote) || !word(unit, unitQuote)
            || !Set.of(".", ",").contains(decimal) || !points.isArray() || points.size() < 2 || points.size() > 8) {
            return null;
        }
        var chart = json.createObjectNode().put("title", title).put("unit", unit);
        var values = chart.putArray("points");
        var names = new HashSet<String>();
        String grouping = ".".equals(decimal) ? "," : ".";
        String integer = "(?:[0-9]+|[0-9]{1,3}(?:" + Pattern.quote(grouping) + "[0-9]{3})+|[0-9]{1,3}(?: [0-9]{3})+)";
        Pattern number = Pattern.compile("[+−-]?" + integer + "(?:" + Pattern.quote(decimal) + "[0-9]+)?");
        for (var point : points) {
            String name = normalize(point.path("name").asString(""));
            String figure = normalize(point.path("figure").asString(""));
            String quote = normalize(point.path("quote").asString(""));
            var label = wordPattern(name).matcher(quote);
            if (name.isEmpty() || !names.add(name.toLowerCase(Locale.ROOT)) || figure.length() > 32 || !evidence.includes(quote)
                || !number.matcher(figure).matches() || !label.find()) {
                return null;
            }
            var figures = Pattern.compile("(?<![\\w.,+−-])(?<!\\d )" + Pattern.quote(figure) + "(?!\\w|[., ]\\d)",
                Pattern.UNICODE_CHARACTER_CLASS).matcher(quote);
            if (figures.results().noneMatch(match -> match.end() <= label.start() || match.start() >= label.end())) {
                return null;
            }
            BigDecimal value = new BigDecimal(figure.replace(grouping, "").replace(" ", "").replace(decimal, ".").replace("−", "-"));
            if (value.abs().compareTo(MAX) > 0) {
                return null;
            }
            values.addObject().put("name", name).put("value", value);
        }
        return chart;
    }

    private static boolean word(String token, String text) {
        return wordPattern(token).matcher(text).find();
    }

    private static Pattern wordPattern(String token) {
        String expression = Set.of("%", "$", "€", "£", "¥", "₫", "₹").contains(token)
            ? Pattern.quote(token) : "(?<!\\w)" + Pattern.quote(token) + "(?!\\w)";
        return Pattern.compile(expression, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    }

    private static String quoteText(String text) {
        return normalize(PassageText.clean(text));
    }

    private static String normalize(String value) {
        return String.join(" ", PassageText.words(value));
    }
}
