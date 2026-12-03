package io.shardsearch.search;

import io.shardsearch.index.IndexDocument;
import io.shardsearch.index.PostingsEnum;
import io.shardsearch.index.SegmentReader;
import io.shardsearch.index.TermInfo;
import java.util.Arrays;
import java.util.List;

/**
 * Evaluates queries over a fixed list of segments, document-at-a-time.
 *
 * <ul>
 *   <li><b>AND</b> (and phrases): a conjunction led by the shortest postings list; every other
 *       list is {@code advance()}d to the lead's document, so cost is driven by the rarest term.
 *   <li><b>OR</b>: an exhaustive union that scores every matching document, or WAND, which keeps
 *       a per-term score upper bound and skips documents that cannot enter the current top k.
 * </ul>
 *
 * <p>Every candidate goes through a {@link TopKCollector}: O(n log k) for n matches. Scores are
 * summed in query-term order so the result is bit-identical to the {@link BruteForceSearcher}
 * oracle and across shards. Thread-safe; all per-query state is local.
 */
public final class IndexSearcher {

    /** Evaluation mode for pure-OR queries: score every match, or Block-Max WAND. */
    public enum Mode { EXHAUSTIVE, WAND }

    /** Upper bounds are inflated by this factor so floating-point rounding can never prune a winner. */
    private static final double UB_SLACK = 1 + 1e-9;

    private final List<? extends SegmentReader> segments;
    private final Scorer scorer;
    private final Scorer titleScorer;
    private final LocalStatistics localStats;

    public IndexSearcher(List<? extends SegmentReader> segments, Scorer scorer) {
        this(segments, scorer, new TitleScorer());
    }

    /** @param titleScorer scores title-field ("t:") terms added by a title-boosted query */
    public IndexSearcher(List<? extends SegmentReader> segments, Scorer scorer, Scorer titleScorer) {
        this.segments = List.copyOf(segments);
        this.scorer = scorer;
        this.titleScorer = titleScorer;
        this.localStats = new LocalStatistics(this.segments);
    }

    public List<? extends SegmentReader> segments() {
        return segments;
    }

    public Scorer scorer() {
        return scorer;
    }

    /** Statistics of this searcher's own documents. */
    public LocalStatistics localStatistics() {
        return localStats;
    }

    public TopDocs search(Query q, int k) {
        return search(q, k, localStats, Mode.WAND);
    }

    public TopDocs search(Query q, int k, TermStatistics stats, Mode mode) {
        TopKCollector collector = new TopKCollector(k);
        if (q.isEmpty()) {
            return new TopDocs(List.of(), 0, 0);
        }
        int m = q.terms().size();
        Scorer.TermWeight[] weights = new Scorer.TermWeight[m];
        boolean[] required = new boolean[m];
        boolean[] needPositions = new boolean[m];
        boolean anyRequired = false;
        for (int i = 0; i < m; i++) {
            String t = q.terms().get(i);
            weights[i] = (q.isTitleTerm(i) ? titleScorer : scorer).weight(stats.docFreq(t), stats.collection());
            required[i] = q.isRequired(i);
            anyRequired |= required[i];
            for (Query.Phrase p : q.phrases()) {
                needPositions[i] |= p.terms().contains(t);
            }
        }
        long[] counters = new long[2]; // matched, postings scored
        for (int s = 0; s < segments.size(); s++) {
            SegmentReader seg = segments.get(s);
            TermInfo[] infos = new TermInfo[m];
            PostingsEnum[] enums = new PostingsEnum[m];
            boolean skipSegment = false;
            int present = 0;
            for (int i = 0; i < m; i++) {
                infos[i] = seg.termInfo(q.terms().get(i));
                if (infos[i] == null) {
                    if (required[i]) {
                        skipSegment = true;
                        break;
                    }
                    continue;
                }
                enums[i] = seg.postings(q.terms().get(i), infos[i], needPositions[i]);
                present++;
            }
            if (skipSegment || present == 0) {
                continue;
            }
            if (anyRequired) {
                conjunction(q, seg, s, weights, required, enums, collector, counters);
            } else if (mode == Mode.WAND) {
                wand(seg, s, weights, infos, enums, collector, counters);
            } else {
                exhaustiveOr(seg, s, weights, enums, collector, counters);
            }
        }
        return new TopDocs(collector.results(), counters[0], counters[1]);
    }

    /** Stored fields of a hit. */
    public IndexDocument document(ScoredDoc hit) {
        return segments.get(hit.segment()).document(hit.doc());
    }

    // ---------------------------------------------------------------- AND (+ optional OR terms)

    private static void conjunction(Query q, SegmentReader seg, int segOrd, Scorer.TermWeight[] w,
                                    boolean[] required, PostingsEnum[] enums, TopKCollector collector,
                                    long[] counters) {
        int m = enums.length;
        int[] req = new int[m];
        int nr = 0;
        for (int i = 0; i < m; i++) {
            if (required[i]) {
                req[nr++] = i;
            }
        }
        int[] order = Arrays.copyOf(req, nr);
        // shortest list leads; sort indices by cost (insertion sort: m is tiny)
        for (int a = 1; a < nr; a++) {
            int x = order[a];
            int b = a - 1;
            while (b >= 0 && enums[order[b]].cost() > enums[x].cost()) {
                order[b + 1] = order[b];
                b--;
            }
            order[b + 1] = x;
        }
        PhraseChecker phrases = q.phrases().isEmpty() ? null : new PhraseChecker(q, enums);
        PostingsEnum lead = enums[order[0]];
        int doc = lead.nextDoc();
        outer:
        while (doc != PostingsEnum.NO_MORE_DOCS) {
            for (int j = 1; j < nr; j++) {
                PostingsEnum e = enums[order[j]];
                int d = e.docID() < doc ? e.advance(doc) : e.docID();
                if (d > doc) {
                    doc = lead.advance(d);
                    continue outer;
                }
            }
            if (phrases != null && !phrases.matches(doc)) {
                doc = lead.nextDoc();
                continue;
            }
            int dl = seg.docLength(doc);
            double score = 0;
            for (int i = 0; i < m; i++) {
                PostingsEnum e = enums[i];
                if (e == null) {
                    continue;
                }
                if (!required[i] && e.docID() < doc) {
                    e.advance(doc);
                }
                if (e.docID() == doc) {
                    score += w[i].score(e.freq(), dl);
                    counters[1]++;
                }
            }
            counters[0]++;
            collector.offer(score, seg.globalId(doc), segOrd, doc);
            doc = lead.nextDoc();
        }
    }

    // ---------------------------------------------------------------- exhaustive OR

    private static void exhaustiveOr(SegmentReader seg, int segOrd, Scorer.TermWeight[] w,
                                     PostingsEnum[] enums, TopKCollector collector, long[] counters) {
        int m = enums.length;
        for (PostingsEnum e : enums) {
            if (e != null) {
                e.nextDoc();
            }
        }
        while (true) {
            int doc = PostingsEnum.NO_MORE_DOCS;
            for (PostingsEnum e : enums) {
                if (e != null && e.docID() < doc) {
                    doc = e.docID();
                }
            }
            if (doc == PostingsEnum.NO_MORE_DOCS) {
                return;
            }
            int dl = seg.docLength(doc);
            double score = 0;
            for (int i = 0; i < m; i++) {
                PostingsEnum e = enums[i];
                if (e != null && e.docID() == doc) {
                    score += w[i].score(e.freq(), dl);
                    counters[1]++;
                    e.nextDoc();
                }
            }
            counters[0]++;
            collector.offer(score, seg.globalId(doc), segOrd, doc);
        }
    }

    // ---------------------------------------------------------------- Block-Max WAND

    /**
     * Block-Max WAND (Broder et al. 2003; Ding and Suel 2011). Keep the term cursors sorted by
     * current docID and walk them, summing each term's global score upper bound, until the sum
     * could beat the heap threshold: that cursor's document is the pivot, and no document before
     * it can make the top k. Then a second, tighter check uses the per-block impacts stored in the
     * skip data (the exact max score of the 128-doc block holding the pivot): if even those
     * cannot reach the threshold, every cursor jumps past the end of the shortest such block
     * without decoding anything in between. Only documents that pass both checks are scored.
     */
    private static void wand(SegmentReader seg, int segOrd, Scorer.TermWeight[] w, TermInfo[] infos,
                             PostingsEnum[] enums, TopKCollector collector, long[] counters) {
        final int none = PostingsEnum.NO_MORE_DOCS;
        int m = enums.length;
        int[] live = new int[m];
        double[] ub = new double[m];
        io.shardsearch.index.ImpactScorer[] impact = new io.shardsearch.index.ImpactScorer[m];
        int n = 0;
        for (int i = 0; i < m; i++) {
            if (enums[i] != null) {
                Scorer.TermWeight wi = w[i];
                impact[i] = wi::score;
                enums[i].nextDoc();
                // tight list-wide bound from stored impacts (falls back to maxTf/minDocLen)
                ub[i] = Math.min(enums[i].maxScore(impact[i]), wi.upperBound(infos[i].maxTf(), infos[i].minDocLen()))
                        * UB_SLACK;
                live[n++] = i;
            }
        }
        while (true) {
            // sort live cursors by docID (insertion sort; nearly sorted after each step)
            for (int a = 1; a < n; a++) {
                int x = live[a];
                int b = a - 1;
                while (b >= 0 && enums[live[b]].docID() > enums[x].docID()) {
                    live[b + 1] = live[b];
                    b--;
                }
                live[b + 1] = x;
            }
            while (n > 0 && enums[live[n - 1]].docID() == none) {
                n--;
            }
            if (n == 0) {
                return;
            }
            double threshold = collector.threshold();
            double acc = 0;
            int pivot = -1;
            for (int p = 0; p < n; p++) {
                acc += ub[live[p]];
                if (acc >= threshold) {
                    pivot = p;
                    break;
                }
            }
            if (pivot < 0) {
                return; // even all terms together cannot reach the top k
            }
            int pivotDoc = enums[live[pivot]].docID();
            while (pivot + 1 < n && enums[live[pivot + 1]].docID() == pivotDoc) {
                pivot++; // cursors already on the pivot belong to the candidate set too
            }
            // block-max check over the candidate cursors
            double blockSum = 0;
            int blockEnd = none;
            for (int p = 0; p <= pivot; p++) {
                int i = live[p];
                int last = enums[i].advanceShallow(pivotDoc);
                blockSum += enums[i].blockMaxScore(impact[i]) * UB_SLACK;
                blockEnd = Math.min(blockEnd, last);
            }
            if (blockSum >= threshold) {
                if (enums[live[0]].docID() == pivotDoc) {
                    int dl = seg.docLength(pivotDoc);
                    double score = 0;
                    for (int i = 0; i < m; i++) { // query-term order for deterministic sums
                        PostingsEnum e = enums[i];
                        if (e != null && e.docID() == pivotDoc) {
                            score += w[i].score(e.freq(), dl);
                            counters[1]++;
                        }
                    }
                    counters[0]++;
                    collector.offer(score, seg.globalId(pivotDoc), segOrd, pivotDoc);
                    for (int p = 0; p <= pivot; p++) {
                        PostingsEnum e = enums[live[p]];
                        if (e.docID() == pivotDoc) {
                            e.nextDoc();
                        }
                    }
                } else {
                    for (int p = 0; p < pivot; p++) {
                        PostingsEnum e = enums[live[p]];
                        if (e.docID() < pivotDoc) {
                            e.advance(pivotDoc);
                        }
                    }
                }
            } else {
                // nothing in [pivotDoc, target) can reach the threshold: skip it wholesale
                int target = blockEnd == none ? none : blockEnd + 1;
                if (pivot + 1 < n) {
                    target = Math.min(target, enums[live[pivot + 1]].docID());
                }
                if (target <= pivotDoc) {
                    target = pivotDoc + 1;
                }
                for (int p = 0; p <= pivot; p++) {
                    PostingsEnum e = enums[live[p]];
                    if (e.docID() < target) {
                        e.advance(target);
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- phrases

    /** Verifies phrase constraints on a document all phrase-term cursors are positioned on. */
    private static final class PhraseChecker {
        private final List<Query.Phrase> phrases;
        private final int[][] termIdx;       // per phrase, index of each phrase term in q.terms()
        private final PostingsEnum[] enums;
        private final int[][] posCache;
        private final int[] posLen;
        private final int[] cachedDoc;

        PhraseChecker(Query q, PostingsEnum[] enums) {
            this.phrases = q.phrases();
            this.enums = enums;
            this.termIdx = new int[phrases.size()][];
            for (int p = 0; p < phrases.size(); p++) {
                List<String> pt = phrases.get(p).terms();
                termIdx[p] = new int[pt.size()];
                for (int j = 0; j < pt.size(); j++) {
                    termIdx[p][j] = q.terms().indexOf(pt.get(j));
                }
            }
            int m = enums.length;
            posCache = new int[m][];
            posLen = new int[m];
            cachedDoc = new int[m];
            Arrays.fill(cachedDoc, -1);
        }

        boolean matches(int doc) {
            for (int p = 0; p < phrases.size(); p++) {
                if (!matches(doc, phrases.get(p).offsets(), termIdx[p])) {
                    return false;
                }
            }
            return true;
        }

        private boolean matches(int doc, int[] offsets, int[] idx) {
            int[] first = positions(idx[0], doc);
            int firstLen = posLen[idx[0]];
            for (int a = 0; a < firstLen; a++) {
                int start = first[a] - offsets[0];
                boolean ok = true;
                for (int j = 1; j < idx.length && ok; j++) {
                    int[] ps = positions(idx[j], doc);
                    ok = Arrays.binarySearch(ps, 0, posLen[idx[j]], start + offsets[j]) >= 0;
                }
                if (ok) {
                    return true;
                }
            }
            return false;
        }

        private int[] positions(int i, int doc) {
            if (cachedDoc[i] != doc) {
                PostingsEnum e = enums[i];
                int f = e.freq();
                if (posCache[i] == null || posCache[i].length < f) {
                    posCache[i] = new int[Math.max(f, 8)];
                }
                for (int j = 0; j < f; j++) {
                    posCache[i][j] = e.nextPosition();
                }
                posLen[i] = f;
                cachedDoc[i] = doc;
            }
            return posCache[i];
        }
    }
}
