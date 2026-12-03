package io.shardsearch.search;

/**
 * Scores title-field terms: BM25 with b = 0 (titles are all short, so no length normalisation),
 * multiplied by a boost. Summed with the body score, it lifts documents whose title contains
 * the query words, e.g. the "Solar System" article for the query "solar system".
 */
public final class TitleScorer implements Scorer {

    public static final double DEFAULT_BOOST = 2.0;

    private final Bm25Scorer bm25 = new Bm25Scorer(Bm25Scorer.DEFAULT_K1, 0.0);
    private final double boost;

    public TitleScorer() {
        this(DEFAULT_BOOST);
    }

    public TitleScorer(double boost) {
        this.boost = boost;
    }

    @Override
    public TermWeight weight(long docFreq, CollectionStats stats) {
        TermWeight w = bm25.weight(docFreq, stats);
        double bst = boost;
        return new TermWeight() {
            @Override
            public double score(int tf, int docLen) {
                return bst * w.score(tf, docLen);
            }

            @Override
            public double upperBound(int maxTf, int minDocLen) {
                return bst * w.upperBound(maxTf, minDocLen);
            }
        };
    }

    @Override
    public String name() {
        return "title(" + boost + "x bm25 b=0)";
    }
}
