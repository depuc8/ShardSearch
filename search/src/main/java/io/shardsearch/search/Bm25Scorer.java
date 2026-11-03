package io.shardsearch.search;

/**
 * Okapi BM25.
 *
 * <pre>
 *   score(t, d) = idf(t) * tf * (k1 + 1) / (tf + k1 * (1 - b + b * |d| / avgdl))
 *   idf(t)      = ln(1 + (N - df + 0.5) / (df + 0.5))
 * </pre>
 *
 * <p>k1 controls term-frequency saturation (how quickly repeated occurrences stop adding score);
 * b controls length normalisation (0 = none, 1 = full). The IDF variant is Lucene's, which never
 * goes negative for very common terms.
 */
public final class Bm25Scorer implements Scorer {

    public static final double DEFAULT_K1 = 1.2;
    public static final double DEFAULT_B = 0.75;

    private final double k1;
    private final double b;

    public Bm25Scorer() {
        this(DEFAULT_K1, DEFAULT_B);
    }

    public Bm25Scorer(double k1, double b) {
        this.k1 = k1;
        this.b = b;
    }

    public static double idf(long docFreq, long docCount) {
        return Math.log(1.0 + (docCount - docFreq + 0.5) / (docFreq + 0.5));
    }

    @Override
    public TermWeight weight(long docFreq, CollectionStats stats) {
        final double idf = idf(docFreq, stats.docCount());
        final double avgdl = Math.max(stats.avgDocLength(), 1e-9);
        final double k1 = this.k1;
        final double b = this.b;
        final double idfK1p1 = idf * (k1 + 1);
        final double normConst = k1 * (1 - b);
        final double normLen = k1 * b / avgdl;
        return new TermWeight() {
            @Override
            public double score(int tf, int docLen) {
                return idfK1p1 * tf / (tf + normConst + normLen * docLen);
            }

            @Override
            public double upperBound(int maxTf, int minDocLen) {
                // increasing in tf, decreasing in docLen: evaluate at the extremes
                return score(maxTf, minDocLen);
            }
        };
    }

    @Override
    public String name() {
        return "bm25(k1=" + k1 + ",b=" + b + ")";
    }
}
