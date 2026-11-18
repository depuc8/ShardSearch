package io.shardsearch.bench;

import io.shardsearch.index.DiskSegment;
import io.shardsearch.index.Index;
import io.shardsearch.index.IndexDocument;
import io.shardsearch.index.TermInfo;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * A benchmark query log built from the corpus itself, so the load mixes rare and very common
 * terms the way real traffic does:
 *
 * <ul>
 *   <li>{@code title}: a random article title (mostly rare terms)</li>
 *   <li>{@code common}: two or three of the most frequent terms</li>
 *   <li>{@code mixed}: a title word plus a common word</li>
 *   <li>{@code rare1}: one term with document frequency between 2 and 50</li>
 *   <li>{@code common1}: one term among the 200 most frequent</li>
 * </ul>
 *
 * Stored one query per line as {@code category<TAB>query}.
 */
public final class QueryLog {

    public record Entry(String category, String query) {
    }

    private QueryLog() {
    }

    public static List<Entry> build(Path indexDir, int n, long seed) throws IOException {
        Random rnd = new Random(seed);
        try (Index idx = Index.open(indexDir, false)) {
            DiskSegment seg = idx.segments().get(0);
            // rank terms by document frequency
            List<String> terms = new ArrayList<>();
            List<Integer> dfs = new ArrayList<>();
            for (Iterator<String> it = seg.terms(); it.hasNext(); ) {
                String t = it.next();
                if (t.chars().allMatch(Character::isLetter) && t.length() > 2) {
                    TermInfo ti = seg.termInfo(t);
                    terms.add(t);
                    dfs.add(ti.docFreq());
                }
            }
            Integer[] order = new Integer[terms.size()];
            for (int i = 0; i < order.length; i++) {
                order[i] = i;
            }
            java.util.Arrays.sort(order, (a, b) -> Integer.compare(dfs.get(b), dfs.get(a)));
            List<String> common = new ArrayList<>();
            for (int i = 0; i < Math.min(200, order.length); i++) {
                common.add(terms.get(order[i]));
            }
            List<String> rare = new ArrayList<>();
            for (int i = 0; i < terms.size(); i++) {
                if (dfs.get(i) >= 2 && dfs.get(i) <= 50) {
                    rare.add(terms.get(i));
                }
            }
            List<Entry> out = new ArrayList<>(n);
            while (out.size() < n) {
                int kind = rnd.nextInt(10);
                if (kind < 4) {
                    out.add(new Entry("title", randomTitle(seg, rnd)));
                } else if (kind < 6) {
                    int m = 2 + rnd.nextInt(2);
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < m; i++) {
                        sb.append(common.get(rnd.nextInt(common.size()))).append(' ');
                    }
                    out.add(new Entry("common", sb.toString().trim()));
                } else if (kind < 8) {
                    String[] words = randomTitle(seg, rnd).split("\\s+");
                    out.add(new Entry("mixed", words[rnd.nextInt(words.length)] + " " + common.get(rnd.nextInt(common.size()))));
                } else if (kind < 9) {
                    out.add(new Entry("rare1", rare.get(rnd.nextInt(rare.size()))));
                } else {
                    out.add(new Entry("common1", common.get(rnd.nextInt(common.size()))));
                }
            }
            return out;
        }
    }

    private static String randomTitle(DiskSegment seg, Random rnd) {
        IndexDocument d = seg.document(rnd.nextInt(seg.docCount()));
        return d.title().replaceAll("[\"()]", " ").trim();
    }

    public static void write(List<Entry> log, Path out) throws IOException {
        List<String> lines = new ArrayList<>();
        for (Entry e : log) {
            lines.add(e.category() + "\t" + e.query());
        }
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.write(out, lines);
    }

    public static List<Entry> read(Path in) throws IOException {
        List<Entry> out = new ArrayList<>();
        for (String line : Files.readAllLines(in)) {
            int tab = line.indexOf('\t');
            if (tab > 0) {
                out.add(new Entry(line.substring(0, tab), line.substring(tab + 1)));
            }
        }
        return out;
    }
}
