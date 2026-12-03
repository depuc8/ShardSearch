package io.shardsearch.search;

import io.shardsearch.analysis.Analyzer;
import io.shardsearch.index.IndexDocument;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The reference oracle: a deliberately naive searcher that shares nothing with the index except
 * the analyzer and the scoring formula. For every query it re-analyses every document from its
 * raw text, counts term frequencies, checks phrases on raw positions and scores with the same
 * {@link Scorer}. O(total corpus size) per query; only for tests on small corpora.
 */
public final class BruteForceSearcher {

    private final List<IndexDocument> docs;
    private final Analyzer analyzer;
    private final Scorer scorer;
    private final Scorer titleScorer = new TitleScorer();
    private final CollectionStats collection;
    private final Map<String, Long> docFreqs = new HashMap<>();

    public BruteForceSearcher(List<IndexDocument> docs, Analyzer analyzer, Scorer scorer) {
        this.docs = List.copyOf(docs);
        this.analyzer = analyzer;
        this.scorer = scorer;
        long tokens = 0;
        for (IndexDocument d : this.docs) {
            List<String> terms = analyzer.terms(d.indexedText());
            tokens += terms.size();
            for (String t : new HashSet<>(terms)) {
                docFreqs.merge(t, 1L, Long::sum);
            }
            List<String> titleTerms = analyzer.terms(d.title());
            for (String t : new HashSet<>(titleTerms)) {
                docFreqs.merge(io.shardsearch.index.MemoryIndex.TITLE_PREFIX + t, 1L, Long::sum);
            }
            if (!titleTerms.isEmpty()) {
                docFreqs.merge(io.shardsearch.index.MemoryIndex.EXACT_TITLE_PREFIX + String.join(" ", titleTerms), 1L, Long::sum);
            }
        }
        this.collection = new CollectionStats(this.docs.size(), tokens);
    }

    /** The statistics the oracle computed by itself. */
    public TermStatistics statistics() {
        return new FixedStatistics(collection, Map.copyOf(docFreqs));
    }

    /** Returns the best k as (globalId, score); segment/doc fields hold the corpus index. */
    public List<ScoredDoc> search(Query q, int k) {
        if (q.isEmpty()) {
            return List.of();
        }
        int m = q.terms().size();
        Scorer.TermWeight[] w = new Scorer.TermWeight[m];
        for (int i = 0; i < m; i++) {
            w[i] = (q.isTitleTerm(i) ? titleScorer : scorer).weight(docFreqs.getOrDefault(q.terms().get(i), 0L), collection);
        }
        List<ScoredDoc> all = new ArrayList<>();
        for (int d = 0; d < docs.size(); d++) {
            IndexDocument doc = docs.get(d);
            Map<String, List<Integer>> positions = new HashMap<>();
            int[] dl = {0};
            analyzer.analyze(doc.indexedText(), (t, p, s, e) -> {
                positions.computeIfAbsent(t, x -> new ArrayList<>()).add(p);
                dl[0]++;
            });
            List<String> titleTerms = new ArrayList<>();
            analyzer.analyze(doc.title(), (t, p, s, e) -> {
                positions.computeIfAbsent(io.shardsearch.index.MemoryIndex.TITLE_PREFIX + t, x -> new ArrayList<>()).add(p);
                titleTerms.add(t);
            });
            if (!titleTerms.isEmpty()) {
                positions.computeIfAbsent(io.shardsearch.index.MemoryIndex.EXACT_TITLE_PREFIX + String.join(" ", titleTerms),
                        x -> new ArrayList<>()).add(0);
            }
            boolean anyMatch = false;
            boolean ok = true;
            for (int i = 0; i < m; i++) {
                boolean has = positions.containsKey(q.terms().get(i));
                anyMatch |= has;
                if (q.isRequired(i) && !has) {
                    ok = false;
                    break;
                }
            }
            if (!ok || !anyMatch || !phrasesMatch(q, positions)) {
                continue;
            }
            double score = 0;
            for (int i = 0; i < m; i++) {
                List<Integer> ps = positions.get(q.terms().get(i));
                if (ps != null) {
                    score += w[i].score(ps.size(), dl[0]);
                }
            }
            all.add(new ScoredDoc(doc.globalId(), score, 0, d));
        }
        all.sort(ScoredDoc.BEST_FIRST);
        return all.subList(0, Math.min(k, all.size()));
    }

    private static boolean phrasesMatch(Query q, Map<String, List<Integer>> positions) {
        for (Query.Phrase p : q.phrases()) {
            List<Integer> first = positions.get(p.terms().get(0));
            boolean found = false;
            for (int start : first) {
                int base = start - p.offsets()[0];
                boolean all = true;
                for (int j = 1; j < p.terms().size() && all; j++) {
                    Set<Integer> ps = new HashSet<>(positions.get(p.terms().get(j)));
                    all = ps.contains(base + p.offsets()[j]);
                }
                if (all) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }
}
