package io.shardsearch.index;

/**
 * A document handed to the indexer.
 *
 * @param globalId corpus-wide document id; used for shard routing (globalId mod S) and as the
 *                 tie-breaker for equal scores so merged results are deterministic
 * @param title    article title (indexed together with the body, and stored)
 * @param text     article body (indexed and stored for snippets)
 */
public record IndexDocument(long globalId, String title, String text) {

    /** The text the analyzer sees: title first so its tokens get the lowest positions. */
    public String indexedText() {
        return title + "\n" + text;
    }
}
