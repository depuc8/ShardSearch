package io.shardsearch.search;

import java.util.Comparator;

/**
 * A scored document inside one searcher.
 *
 * @param globalId corpus-wide id; breaks score ties (lower id wins) identically on every node
 * @param score    the document's score
 * @param segment  ordinal of the segment holding the document
 * @param doc      local docID within that segment
 */
public record ScoredDoc(long globalId, double score, int segment, int doc) {

    /** Best first: higher score, then lower globalId. The one ordering used everywhere. */
    public static final Comparator<ScoredDoc> BEST_FIRST =
            Comparator.comparingDouble(ScoredDoc::score).reversed().thenComparingLong(ScoredDoc::globalId);

    /** True if (score, globalId) ranks strictly better than (otherScore, otherId). */
    public static boolean better(double score, long id, double otherScore, long otherId) {
        return score > otherScore || (score == otherScore && id < otherId);
    }
}
