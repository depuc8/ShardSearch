package io.shardsearch.analysis;

/**
 * One analysed token.
 *
 * @param term        the normalised term (lowercased, stemmed)
 * @param position    token position in the source text; stop words still consume a position so
 *                    that phrase queries see the same gaps at index time and query time
 * @param startOffset char offset of the first character of the raw token in the source text
 * @param endOffset   char offset one past the last character of the raw token
 */
public record Token(String term, int position, int startOffset, int endOffset) {
}
