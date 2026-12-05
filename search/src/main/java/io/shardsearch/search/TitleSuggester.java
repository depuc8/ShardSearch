package io.shardsearch.search;

import io.shardsearch.analysis.Analyzer;
import io.shardsearch.analysis.PorterStemmer;
import io.shardsearch.index.DiskSegment;
import io.shardsearch.index.MemoryIndex;
import io.shardsearch.index.PostingsEnum;
import io.shardsearch.index.SegmentReader;
import io.shardsearch.index.TermInfo;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Title autocomplete over the whole-title terms ("T:solar system") the indexer writes. The
 * dictionary is sorted, so finding every title that starts with a prefix is a binary search plus
 * a short range scan. Completed words are analysed normally; the word still being typed is
 * matched both as typed and stemmed (Porter shortens "sys" to "sy"), so "solar sys" finds
 * "T:solar system". Candidates are ranked by article length as a popularity proxy.
 */
public final class TitleSuggester {

    /** One suggestion inside this searcher. */
    public record Suggestion(long globalId, String title, double weight, int segment, int doc) {
    }

    private static final int MAX_CANDIDATE_TERMS = 2000;

    private final List<? extends SegmentReader> segments;
    private final Analyzer analyzer;

    public TitleSuggester(List<? extends SegmentReader> segments, Analyzer analyzer) {
        this.segments = segments;
        this.analyzer = analyzer;
    }

    public List<Suggestion> suggest(String typed, int k) {
        Set<String> prefixes = prefixes(typed);
        if (prefixes.isEmpty()) {
            return List.of();
        }
        PriorityQueue<Suggestion> top = new PriorityQueue<>((a, b) -> Double.compare(a.weight(), b.weight()));
        Set<Long> seen = new java.util.HashSet<>();
        for (int s = 0; s < segments.size(); s++) {
            if (!(segments.get(s) instanceof DiskSegment seg)) {
                continue;
            }
            for (String p : prefixes) {
                for (String term : seg.termsWithPrefix(p, MAX_CANDIDATE_TERMS)) {
                    TermInfo ti = seg.termInfo(term);
                    PostingsEnum pe = seg.postings(term, ti, false);
                    for (int d = pe.nextDoc(); d != PostingsEnum.NO_MORE_DOCS; d = pe.nextDoc()) {
                        long gid = seg.globalId(d);
                        if (!seen.add(gid)) {
                            continue;
                        }
                        double w = seg.docLength(d);
                        if (top.size() < k) {
                            top.add(new Suggestion(gid, null, w, s, d));
                        } else if (w > top.peek().weight()) {
                            top.poll();
                            top.add(new Suggestion(gid, null, w, s, d));
                        }
                    }
                }
            }
        }
        List<Suggestion> out = new ArrayList<>();
        for (Suggestion sg : top) {
            String title = segments.get(sg.segment()).document(sg.doc()).title();
            out.add(new Suggestion(sg.globalId(), title, sg.weight(), sg.segment(), sg.doc()));
        }
        out.sort((a, b) -> a.weight() != b.weight() ? Double.compare(b.weight(), a.weight())
                : Long.compare(a.globalId(), b.globalId()));
        return out;
    }

    /** Dictionary prefixes to scan for what the user has typed so far. */
    Set<String> prefixes(String typed) {
        String lower = typed.toLowerCase(java.util.Locale.ROOT);
        boolean endsWithSpace = !lower.isEmpty() && Character.isWhitespace(lower.charAt(lower.length() - 1));
        List<String> all = analyzer.terms(lower);
        Set<String> out = new LinkedHashSet<>();
        if (all.isEmpty()) {
            return out;
        }
        if (endsWithSpace) {
            out.add(MemoryIndex.EXACT_TITLE_PREFIX + String.join(" ", all) + " ");
            out.add(MemoryIndex.EXACT_TITLE_PREFIX + String.join(" ", all));
            return out;
        }
        String done = String.join(" ", all.subList(0, all.size() - 1));
        String base = MemoryIndex.EXACT_TITLE_PREFIX + (done.isEmpty() ? "" : done + " ");
        // the partial last word, raw (no stemming) and stemmed
        String[] words = lower.trim().split("[^\\p{L}\\p{N}]+");
        String partial = words.length == 0 ? "" : words[words.length - 1];
        if (!partial.isEmpty()) {
            out.add(base + partial);
            out.add(base + new PorterStemmer().stem(partial));
        }
        out.add(base + all.get(all.size() - 1));
        return out;
    }
}
