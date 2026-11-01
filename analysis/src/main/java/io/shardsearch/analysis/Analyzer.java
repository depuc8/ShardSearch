package io.shardsearch.analysis;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns raw text into a stream of normalised terms.
 *
 * <p>The same analyzer instance (or an equal configuration) must be used at index time and at
 * query time; any difference silently loses matches.
 */
public interface Analyzer {

    /** Callback invoked for each token. Avoids allocating a list on the indexing hot path. */
    @FunctionalInterface
    interface TokenSink {
        void accept(String term, int position, int startOffset, int endOffset);
    }

    /** Streams every token of {@code text} into {@code sink}. */
    void analyze(CharSequence text, TokenSink sink);

    /** Convenience: all tokens as a list. */
    default List<Token> tokens(CharSequence text) {
        List<Token> out = new ArrayList<>();
        analyze(text, (t, p, s, e) -> out.add(new Token(t, p, s, e)));
        return out;
    }

    /** Convenience: just the terms, in order. */
    default List<String> terms(CharSequence text) {
        List<String> out = new ArrayList<>();
        analyze(text, (t, p, s, e) -> out.add(t));
        return out;
    }

    /** Name and version of this pipeline, stored in segment headers to catch mismatches. */
    String id();
}
