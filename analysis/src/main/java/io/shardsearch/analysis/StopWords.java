package io.shardsearch.analysis;

import java.util.Set;

/** Stop word lists. */
public final class StopWords {

    private StopWords() {
    }

    /**
     * The classic English stop set (the same 33 words Lucene's EnglishAnalyzer uses), so the
     * ranking comparison against Lucene isolates scoring differences rather than analysis ones.
     */
    public static final Set<String> ENGLISH = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "but", "by",
            "for", "if", "in", "into", "is", "it", "no", "not", "of",
            "on", "or", "such", "that", "the", "their", "then", "there",
            "these", "they", "this", "to", "was", "will", "with");
}
