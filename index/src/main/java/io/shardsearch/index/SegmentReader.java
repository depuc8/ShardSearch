package io.shardsearch.index;

import java.io.Closeable;
import java.util.Iterator;

/**
 * Read access to one immutable segment: a complete inverted index over a set of documents with
 * local docIDs {@code 0..docCount()-1}.
 *
 * <p>Implementations: the in-memory buffer used before a flush, and the memory-mapped on-disk
 * segment. Searchers only ever see this interface.
 */
public interface SegmentReader extends Closeable {

    String name();

    int docCount();

    /** Sum of all document lengths (indexed tokens); with docCount this gives the average length. */
    long totalTokens();

    /** Number of distinct terms. */
    int termCount();

    /** Term statistics, or null if the term does not occur in this segment. O(log V). */
    TermInfo termInfo(String term);

    /**
     * Streams the postings of {@code term}; {@code info} must be this segment's
     * {@link #termInfo(String)} for the same term (passed in to avoid a second dictionary lookup).
     */
    PostingsEnum postings(String term, TermInfo info, boolean withPositions);

    /** All terms in sorted order (used by merging and statistics). */
    Iterator<String> terms();

    /** Number of indexed tokens in a document. */
    int docLength(int doc);

    /** Corpus-wide id of a local document. */
    long globalId(int doc);

    /** Stored title and text of a local document. */
    IndexDocument document(int doc);

    /** Identifier of the analyzer that produced the segment. */
    String analyzerId();

    @Override
    default void close() {
    }
}
