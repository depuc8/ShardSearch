package io.shardsearch.index;

/**
 * Scores a (term frequency, document length) pair. The index module stays independent of any
 * ranking function: searchers pass their per-term BM25 weight in as one of these, and postings
 * use it to turn stored impacts into score upper bounds. Must be non-decreasing in tf and
 * non-increasing in docLen.
 */
@FunctionalInterface
public interface ImpactScorer {
    double score(int tf, int docLen);
}
