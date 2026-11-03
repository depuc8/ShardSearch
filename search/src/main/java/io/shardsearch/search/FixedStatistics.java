package io.shardsearch.search;

import java.util.Map;

/** Statistics supplied from outside, e.g. global sums computed by the broker. */
public record FixedStatistics(CollectionStats collection, Map<String, Long> docFreqs) implements TermStatistics {

    @Override
    public long docFreq(String term) {
        return docFreqs.getOrDefault(term, 0L);
    }
}
