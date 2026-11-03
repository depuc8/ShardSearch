package io.shardsearch.search;

/** Classic log-tf * idf scoring without length normalisation; an alternative Scorer for comparison. */
public final class TfIdfScorer implements Scorer {

    @Override
    public TermWeight weight(long docFreq, CollectionStats stats) {
        final double idf = Math.log((double) (stats.docCount() + 1) / (docFreq + 1)) + 1.0;
        return new TermWeight() {
            @Override
            public double score(int tf, int docLen) {
                return (1 + Math.log(tf)) * idf;
            }

            @Override
            public double upperBound(int maxTf, int minDocLen) {
                return score(maxTf, minDocLen);
            }
        };
    }

    @Override
    public String name() {
        return "tfidf";
    }
}
