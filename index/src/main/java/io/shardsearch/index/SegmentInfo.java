package io.shardsearch.index;

/** Summary of a written segment. */
public record SegmentInfo(String name, int docCount, long totalTokens, int termCount, long sizeBytes) {
}
