package io.shardsearch.search;

/**
 * Collection-level statistics BM25 needs.
 *
 * @param docCount    number of documents (N)
 * @param totalTokens sum of document lengths, so avgdl = totalTokens / docCount
 */
public record CollectionStats(long docCount, long totalTokens) {

    public double avgDocLength() {
        return docCount == 0 ? 0 : (double) totalTokens / docCount;
    }

    public CollectionStats plus(CollectionStats o) {
        return new CollectionStats(docCount + o.docCount, totalTokens + o.totalTokens);
    }
}
