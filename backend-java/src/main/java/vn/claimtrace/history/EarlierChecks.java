package vn.claimtrace.history;

import java.text.Normalizer;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import vn.claimtrace.api.ApiInput;
import vn.claimtrace.api.SessionAuthenticator;

@RestController
class EarlierChecks {
    private static final Pattern NUMBERS = Pattern.compile("\\d[\\d.,\\s]*\\d|\\d", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern SENTENCES = Pattern.compile("(?<=[.!?])\\s+|\\n+", Pattern.UNICODE_CHARACTER_CLASS);
    private final JdbcClient db;
    private final SessionAuthenticator auth;

    private record Match(String checkId, String claimId, int position, String text, String verdict, String checkedAt,
                         double similarity) {}
    private record Link(String checkId, String title, long claimCount, String checkedAt) {}
    private record Candidate(String check, String id, int position, String text, String verdict, String date, OffsetDateTime time) {}
    private record Matches(List<Match> claims, Link link) {}

    EarlierChecks(JdbcClient db, SessionAuthenticator auth) {
        this.db = db;
        this.auth = auth;
    }

    @PostMapping("/api/checks/similar")
    Matches earlier(@RequestBody JsonNode body, HttpServletRequest request) {
        String text = optional(body, "text", 5000);
        String url = optional(body, "url", 2048).strip().replaceFirst("/+$", "");
        String user = auth.optionalUser(request);
        return user == null ? new Matches(List.of(), null)
            : new Matches(ApiInput.length(text.strip()) < 12 ? List.of() : similar(user, text), url.isEmpty() ? null : link(user, url));
    }

    private static String optional(JsonNode body, String name, int limit) {
        var value = body.path(name);
        return value.isNull() || value.isMissingNode() ? "" : ApiInput.text(value, limit, "Enter valid text or a URL.");
    }

    private Link link(String user, String url) {
        return db.sql("""
            select ch.id, coalesce(nullif(ch.article->>'title',''),ch.title) as title,
                coalesce(ch.completed_at,ch.updated_at) as checked_at,
                (select count(*) from claims where check_id = ch.id) as claim_count
            from checks ch where user_id = :user and status = 'completed' and input_url in (:url,:slash)
            order by created_at desc limit 1
            """).param("user", user).param("url", url).param("slash", url + "/")
            .query((row, index) -> new Link(row.getString("id"), row.getString("title"),
                row.getLong("claim_count"), HistoryJson.time(row, "checked_at")))
            .optional().filter(link -> link.claimCount() > 0).orElse(null);
    }

    private List<Match> similar(String user, String text) {
        var candidates = db.sql("""
            with candidates as (
                select c.check_id,c.id,c.position,c.text,ch.created_at
                from claims c join checks ch on ch.id=c.check_id
                where ch.user_id=:user and ch.status='completed' and c.status='assessed'
                order by ch.created_at desc limit 500
            )
            select c.*,v.label,v.created_at as checked_at from candidates c
                cross join lateral (select label,created_at from verdicts where claim_id=c.id order by version desc,id desc limit 1) v
            order by c.created_at desc
            """).param("user", user).query((row, index) -> new Candidate(row.getString("check_id"), row.getString("id"),
                row.getInt("position"), row.getString("text"), row.getString("label"), HistoryJson.time(row, "checked_at"),
                row.getObject("checked_at", OffsetDateTime.class))).list();
        var parts = new ArrayList<String>();
        parts.add(text.strip());
        var sentences = SENTENCES.splitAsStream(text).map(String::strip).filter(part -> !part.isEmpty()).toList();
        if (sentences.size() > 1) {
            parts.addAll(sentences);
        }
        var samples = parts.stream().map(ClaimText::from).toList();
        var scored = new LinkedHashMap<String, Map.Entry<Candidate, Double>>();
        for (var candidate : candidates) {
            var claim = ClaimText.from(candidate.text());
            if (!scored.containsKey(claim.normal())) {
                double value = samples.stream().mapToDouble(sample -> comparison(sample, claim)).max().orElse(0);
                if (value >= 0.75) {
                    scored.put(claim.normal(), Map.entry(candidate, Math.rint(value * 100) / 100));
                }
            }
        }
        return scored.values().stream().sorted(Map.Entry.comparingByKey(Comparator.comparing(Candidate::time).reversed())).limit(3)
            .map(pair -> {
                var item = pair.getKey();
                return new Match(item.check(), item.id(), item.position(), item.text(), item.verdict(), item.date(), pair.getValue());
            }).toList();
    }

    private record ClaimText(String normal, Set<String> words, Set<String> figures) {
        static ClaimText from(String text) {
            String normal = Normalizer.normalize(text.toLowerCase(Locale.ROOT).replace("đ", "d").replace("ß", "ss"), Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "").replaceAll("[^\\p{L}\\p{N}_]+", " ").strip();
            var figures = NUMBERS.matcher(text).results().map(match -> match.group().replaceAll("(?U)[.,\\s]", ""))
                .collect(Collectors.toSet());
            return new ClaimText(normal, new HashSet<>(PassageText.words(normal)), figures);
        }
    }

    private static double comparison(ClaimText left, ClaimText right) {
        if (left.words().isEmpty() || right.words().isEmpty() || !left.figures().equals(right.figures())) {
            return 0;
        }
        long shared = left.words().stream().filter(right.words()::contains).count();
        double wordOverlap = (double) shared / Math.max(left.words().size(), right.words().size());
        return Math.max(wordOverlap, matchingBlocks(left.normal(), right.normal()));
    }

    // Match contiguous blocks in sequence, using the same tie order as Python's SequenceMatcher.
    private static double matchingBlocks(String left, String right) {
        int[] a = left.codePoints().toArray();
        int[] b = right.codePoints().toArray();
        var positions = new HashMap<Integer, List<Integer>>();
        for (int index = 0; index < b.length; index++) {
            positions.computeIfAbsent(b[index], ignored -> new ArrayList<>()).add(index);
        }
        if (b.length >= 200) {
            positions.values().removeIf(indices -> indices.size() > b.length / 100 + 1);
        }
        var blocks = new ArrayDeque<int[]>();
        blocks.push(new int[] {0, a.length, 0, b.length});
        int matches = 0;
        while (!blocks.isEmpty()) {
            int[] range = blocks.pop();
            int bestA = range[0];
            int bestB = range[2];
            int best = 0;
            Map<Integer, Integer> previous = Map.of();
            for (int i = range[0]; i < range[1]; i++) {
                var current = new HashMap<Integer, Integer>();
                for (int j : positions.getOrDefault(a[i], List.of())) {
                    if (j >= range[2] && j < range[3]) {
                        int length = previous.getOrDefault(j - 1, 0) + 1;
                        current.put(j, length);
                        if (length > best) {
                            best = length;
                            bestA = i - length + 1;
                            bestB = j - length + 1;
                        }
                    }
                }
                previous = current;
            }
            while (bestA > range[0] && bestB > range[2] && a[bestA - 1] == b[bestB - 1]) {
                bestA--;
                bestB--;
                best++;
            }
            while (bestA + best < range[1] && bestB + best < range[3] && a[bestA + best] == b[bestB + best]) {
                best++;
            }
            if (best > 0) {
                matches += best;
                if (range[0] < bestA && range[2] < bestB) {
                    blocks.push(new int[] {range[0], bestA, range[2], bestB});
                }
                if (bestA + best < range[1] && bestB + best < range[3]) {
                    blocks.push(new int[] {bestA + best, range[1], bestB + best, range[3]});
                }
            }
        }
        return 2.0 * matches / (a.length + b.length);
    }
}
