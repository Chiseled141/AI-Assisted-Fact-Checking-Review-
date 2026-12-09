package vn.claimtrace.history;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.jsoup.parser.Parser;

public final class PassageText {
    private static final int MAX_WORDS = 120;
    private static final int MAX_EXCERPT = 280;
    private static final Pattern LINES = Pattern.compile("\\R|[\\x1c-\\x1e]");
    private static final Pattern SPACES = Pattern.compile("[\\s\\x1c-\\x1f]+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern EDGE_SPACES = Pattern.compile("^" + SPACES + "|" + SPACES + "$", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern TRAILING_SPACES = Pattern.compile(SPACES + "$", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern FRED_END = Pattern.compile("\\n(?:Updated:|Fullscreen|Notes|Suggested Citation:)");
    private static final Pattern IMAGE_CAPTION = Pattern.compile("^\\[?(?:Image|Photo)\\s+\\d+[:\\]]", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern NAVIGATION = Pattern.compile(
        "select automatic updates|make it responsive|see fred help|back to top|skip to (?:main )?content|"
        + "copy to clipboard|cookie settings|subscribe to (?:read|continue)|sign in to (?:read|continue)", Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STANDALONE_LINK = Pattern.compile("\\[[^\\n]+\\]\\(https?://[^\\n]+\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^\\[\\]\\n]+)\\]\\([^\\s\\n]*\\)", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern ANCHOR = Pattern.compile("\\[([^\\[\\]\\n]+)\\]\\(#[^)]*\\)");
    private static final Pattern URL = Pattern.compile("https?://\\S+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern HEADING = Pattern.compile("^\\s{0,3}#{1,6}\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern BOLD = Pattern.compile("(?<!\\w)(\\*\\*|__)(.+?)\\1(?!\\w)", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("[|\\-:\\s]*", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_]+");
    private static final Pattern SENTENCE_END = Pattern.compile("(?<!\\b[A-Z]\\.)(?<=[.!?])\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Set<String> STOP_WORDS = Set.of(("""
        a an the of to in on at for from with by as and or is are was were be been it its that this their
        has have had can could would should will did does do not no than then into about
        là và của ở có được đã những các một vào trong với cho từ này đó
        """).strip().split("\\s+"));

    private PassageText() {}

    static String strip(String text) {
        return EDGE_SPACES.matcher(text).replaceAll("");
    }

    public static List<String> words(String text) {
        String stripped = strip(text);
        return stripped.isEmpty() ? List.of() : List.of(SPACES.split(stripped));
    }

    static List<String> lines(String text) {
        return Arrays.asList(LINES.split(text));
    }

    public static String clean(String text) {
        var observations = text.indexOf("\nObservations\n");
        if (observations >= 0 && text.contains("Permalink/Embed")) {
            var previousLines = lines(text.substring(0, observations));
            String header = previousLines.reversed().stream()
                .filter(line -> !line.isBlank() && !line.matches("(?U)[=\\-\\s]+"))
                .findFirst().orElse("");
            text = header + text.substring(observations);
            var end = FRED_END.matcher(text);
            if (end.find()) {
                text = text.substring(0, end.start());
            }
        }

        var article = new ArrayList<String>();
        for (String line : lines(text)) {
            String stripped = strip(line);
            if (stripped.contains("![") || IMAGE_CAPTION.matcher(stripped).find()
                || NAVIGATION.matcher(stripped).find() || STANDALONE_LINK.matcher(stripped).matches()) {
                continue;
            }
            line = LINK.matcher(line).replaceAll("$1");
            line = ANCHOR.matcher(line).replaceAll("$1");
            line = URL.matcher(line).replaceAll("");
            line = HEADING.matcher(line).replaceAll("");
            line = BOLD.matcher(line).replaceAll("$2");
            if (!TABLE_SEPARATOR.matcher(line).matches()) {
                article.add(TRAILING_SPACES.matcher(line).replaceAll(""));
            }
        }
        return strip(Parser.unescapeEntities(String.join("\n", article), false));
    }

    static String fallbackExcerpt(String cleanPage, String claim) {
        List<String> passages = splitPassages(cleanPage);
        if (passages.isEmpty()) {
            return "";
        }
        String passage = passages.size() == 1 ? passages.getFirst() : mostRelevant(passages, claim);
        if (passage.codePointCount(0, passage.length()) <= MAX_EXCERPT) {
            return passage;
        }
        String firstSentence = SENTENCE_END.split(passage, 2)[0];
        if (firstSentence.codePointCount(0, firstSentence.length()) <= MAX_EXCERPT) {
            return firstSentence;
        }
        String prefix = passage.substring(0, passage.offsetByCodePoints(0, MAX_EXCERPT));
        int cut = prefix.lastIndexOf(' ');
        return (cut < 0 ? prefix : prefix.substring(0, cut)) + "…";
    }

    private static List<String> splitPassages(String cleanPage) {
        var passages = new ArrayList<String>();
        var remainder = new ArrayList<String>();
        for (String line : cleanPage.split("\\n+")) {
            var words = words(line);
            if (!remainder.isEmpty() && remainder.size() + words.size() > MAX_WORDS) {
                passages.add(String.join(" ", remainder));
                remainder.clear();
            }
            int start = 0;
            for (; start + MAX_WORDS <= words.size(); start += MAX_WORDS) {
                passages.add(String.join(" ", words.subList(start, start + MAX_WORDS)));
            }
            remainder.addAll(words.subList(start, words.size()));
        }
        if (!remainder.isEmpty()) {
            passages.add(String.join(" ", remainder));
        }
        return passages;
    }

    private static String mostRelevant(List<String> passages, String claim) {
        var corpus = passages.stream().map(PassageText::tokens).toList();
        double averageLength = corpus.stream().mapToInt(List::size).average().orElse(0);
        if (averageLength == 0) {
            return passages.getFirst();
        }

        var documentsPerWord = new HashMap<String, Integer>();
        var counts = new ArrayList<Map<String, Integer>>();
        for (var document : corpus) {
            var countsInPassage = new HashMap<String, Integer>();
            document.forEach(word -> countsInPassage.merge(word, 1, Integer::sum));
            countsInPassage.keySet().forEach(word -> documentsPerWord.merge(word, 1, Integer::sum));
            counts.add(countsInPassage);
        }

        // The same BM25+ constants as rank_bm25. Ties keep the first passage in source order.
        double bestScore = Double.NEGATIVE_INFINITY;
        int best = 0;
        List<String> query = tokens(claim);
        for (int index = 0; index < corpus.size(); index++) {
            double score = 0;
            double norm = 1.5 * (0.25 + 0.75 * corpus.get(index).size() / averageLength);
            for (String term : query) {
                Integer documents = documentsPerWord.get(term);
                if (documents != null) {
                    int frequency = counts.get(index).getOrDefault(term, 0);
                    score += Math.log((corpus.size() + 1.0) / documents) * (1 + frequency * 2.5 / (norm + frequency));
                }
            }
            if (score > bestScore) {
                best = index;
                bestScore = score;
            }
        }
        return passages.get(best);
    }

    private static List<String> tokens(String text) {
        return WORD.matcher(text.toLowerCase(Locale.ROOT)).results()
            .map(match -> match.group()).filter(term -> !STOP_WORDS.contains(term)).toList();
    }
}
