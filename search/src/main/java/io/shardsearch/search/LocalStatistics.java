package io.shardsearch.search;

import io.shardsearch.index.SegmentReader;
import io.shardsearch.index.TermInfo;
import java.util.List;

/** Statistics summed over the segments of one searcher ("local IDF" in a sharded cluster). */
public final class LocalStatistics implements TermStatistics {

    private final List<? extends SegmentReader> segments;
    private final CollectionStats collection;

    public LocalStatistics(List<? extends SegmentReader> segments) {
        this.segments = segments;
        long n = 0;
        long tokens = 0;
        for (SegmentReader s : segments) {
            n += s.docCount();
            tokens += s.totalTokens();
        }
        this.collection = new CollectionStats(n, tokens);
    }

    @Override
    public CollectionStats collection() {
        return collection;
    }

    @Override
    public long docFreq(String term) {
        long df = 0;
        for (SegmentReader s : segments) {
            TermInfo ti = s.termInfo(term);
            if (ti != null) {
                df += ti.docFreq();
            }
        }
        return df;
    }
}
