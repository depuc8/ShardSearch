package io.shardsearch.search;

/**
 * A ranking function that scores each query term independently; a document's score is the sum
 * of its term scores. BM25 is the default; others plug in behind this interface.
 */
public interface Scorer {

    /** Precomputes everything that depends only on the term and the collection. */
    TermWeight weight(long docFreq, CollectionStats stats);

    String name();

    /** Score contribution of one term. */
    interface TermWeight {

        /** Score for a document of length {@code docLen} containing the term {@code tf} times. */
        double score(int tf, int docLen);

        /**
         * An upper bound on {@link #score} for any document in a postings list whose largest tf is
         * {@code maxTf} and shortest document is {@code minDocLen}. Used by WAND.
         */
        double upperBound(int maxTf, int minDocLen);
    }
}
