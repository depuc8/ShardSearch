package io.shardsearch.search;

/**
 * Where IDF inputs come from. A single node uses its own counts ({@link LocalStatistics}); a
 * sharded cluster can pass the sums over all shards ({@link FixedStatistics}) so that every
 * shard scores a document exactly as a single node would ("global IDF").
 */
public interface TermStatistics {

    CollectionStats collection();

    /** Number of documents containing {@code term}. */
    long docFreq(String term);
}
