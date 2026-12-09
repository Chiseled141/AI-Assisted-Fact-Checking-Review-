package vn.claimtrace.history;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

record EvidenceExcerpt(String excerpt, Table table) {
    private static final Pattern YEAR = Pattern.compile("(?:FY)?(?:19|20)\\d{2}(?:[/–-]\\d{2,4})?[a-z]?",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern TABLE_CELL = Pattern.compile("[-−–+]?\\(?\\d[\\d.,]*\\)?%?|n/?a|[-–—.]{1,2}",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern DIGIT = Pattern.compile("\\p{Nd}");
    private static final Pattern LETTERS = Pattern.compile("[\\p{L}\\p{Nl}\\p{No}]{2}");

    record Table(List<String> columns, List<List<String>> rows, List<Integer> quoted) {}

    static EvidenceExcerpt fromSavedSource(String original, String sourceText, String claim) {
        String quote = PassageText.clean(original);
        boolean markdown = !cells(quote).isEmpty();
        int yearlyCells = quote.contains("\n") || markdown ? 0 : numberedColumns(quote);
        if (!quote.isEmpty() && (!markdown || quote.contains("\n"))
            && yearlyCells == 0 && cells(original).isEmpty()) {
            return new EvidenceExcerpt(quote, null);
        }
        String page = PassageText.clean(sourceText);
        var lines = PassageText.lines(page).stream()
            .map(line -> String.join(" ", PassageText.words(line)))
            .filter(line -> !line.isEmpty()).toList();
        return new EvidenceExcerpt(
            quote.isEmpty() ? PassageText.fallbackExcerpt(page, claim) : withHeadings(quote, lines, markdown, yearlyCells),
            quotedTable(original, lines)
        );
    }

    private static Table quotedTable(String original, List<String> lines) {
        if (cells(original).isEmpty()) {
            return null;
        }
        int quotedRow = containingLine(original, lines);
        var heading = markdownHeading(original, lines, quotedRow);
        if (heading == null) {
            return null;
        }
        int firstQuoted = quotedRow - heading.index() - 1;
        int quoteCount = (cells(original).size() + 1) / (heading.cells().size() + 1);
        var rows = new ArrayList<List<String>>();
        var marked = new ArrayList<Integer>();
        for (int line = heading.index() + 1; line < lines.size(); line++) {
            var row = cells(lines.get(line));
            if (row.size() != heading.cells().size()) {
                break;
            }
            int index = line - heading.index() - 1;
            boolean inQuote = index >= firstQuoted && index < firstQuoted + quoteCount;
            if (inQuote) {
                marked.add(rows.size());
            }
            if (index < 8 || inQuote) {
                rows.add(row);
            }
        }
        return marked.isEmpty() ? null : new Table(heading.cells(), rows, marked);
    }

    private static String withHeadings(String quote, List<String> lines, boolean markdown, int cellCount) {
        if (quote.contains("\n")) {
            return quote;
        }
        if (markdown) {
            var heading = markdownHeading(quote, lines, containingLine(quote, lines));
            return heading == null ? quote : lines.get(heading.index()) + "\n" + quote;
        }

        if (cellCount == 0) {
            return quote;
        }
        int row = containingLine(quote, lines);
        for (int index = row; index >= Math.max(0, row - 60); index--) {
            var above = PassageText.words(lines.get(index));
            if (yearCount(above) == cellCount) {
                return String.join(" ", above.subList(above.size() - cellCount, above.size())) + " " + quote;
            }
        }
        return quote;
    }

    private static int numberedColumns(String quote) {
        var words = PassageText.words(quote);
        int labelLength = words.size();
        while (labelLength > 0 && TABLE_CELL.matcher(words.get(labelLength - 1)).matches()) {
            labelLength--;
        }
        int cellCount = words.size() - labelLength;
        if (cellCount < 3 || words.subList(0, labelLength).stream().noneMatch(word -> LETTERS.matcher(word).find())) {
            return 0;
        }
        for (int end = 3; end <= labelLength; end++) {
            if (yearCount(words.subList(0, end)) >= 3) {
                return 0;
            }
        }
        return cellCount;
    }

    private static List<String> cells(String line) {
        String row = PassageText.strip(line);
        if (row.length() < 5 || !row.startsWith("|") || !row.endsWith("|")) {
            return List.of();
        }
        var columns = row.substring(1, row.length() - 1).split("\\|", -1);
        return columns.length < 2 ? List.of() : Arrays.stream(columns).map(PassageText::strip).toList();
    }

    private static int containingLine(String quote, List<String> lines) {
        int start = String.join(" ", lines).indexOf(String.join(" ", PassageText.words(quote)));
        if (start < 0) {
            return -1;
        }
        int offset = 0;
        for (int line = 0; line < lines.size(); line++) {
            offset += lines.get(line).length() + 1;
            if (offset > start) {
                return line;
            }
        }
        return -1;
    }

    private static int yearCount(List<String> words) {
        int count = 0;
        while (count < words.size() && YEAR.matcher(words.get(words.size() - count - 1)).matches()) {
            count++;
        }
        return count;
    }

    private record Heading(int index, List<String> cells) {}

    private static Heading markdownHeading(String quote, List<String> lines, int row) {
        if (row <= 0) {
            return null;
        }
        int top = row;
        while (top > 0 && !cells(lines.get(top - 1)).isEmpty()) {
            top--;
        }
        List<String> headings = cells(lines.get(top));
        long worded = headings.stream().filter(cell -> !cell.isEmpty() && !DIGIT.matcher(cell).find()).count();
        boolean fits = headings.size() >= 2 && (cells(quote).size() + 1) % (headings.size() + 1) == 0;
        return top == row || !fits || worded * 2 < headings.size() ? null : new Heading(top, headings);
    }
}
