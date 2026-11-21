package io.shardsearch.index;

/**
 * Streams one term's postings in increasing docID order without materialising the list, so a
 * very common term costs O(1) memory.
 *
 * <p>Usage follows the familiar iterator protocol: {@link #docID()} is -1 before the first call
 * to {@link #nextDoc()} or {@link #advance(int)} and {@link #NO_MORE_DOCS} once exhausted.
 */
public interface PostingsEnum {

    int NO_MORE_DOCS = Integer.MAX_VALUE;

    /** Current docID, -1 before iteration starts, {@link #NO_MORE_DOCS} at the end. */
    int docID();

    /** Moves to the next document and returns its docID. */
    int nextDoc();

    /**
     * Moves to the first document whose docID is {@code >= target} and returns it. Target must be
     * greater than the current docID. Implementations may use skip data to jump ahead.
     */
    int advance(int target);

    /** Term frequency in the current document. */
    int freq();

    /**
     * Next position of the term in the current document; call at most {@link #freq()} times per
     * document. Only valid if the enum was opened with positions.
     */
    int nextPosition();

    /** Number of documents in this postings list (its document frequency). */
    int cost();

    /**
     * Block-max support: moves the block pointer (not the doc cursor) to the block containing the
     * first docID {@code >= target} and returns that block's last docID, or {@link #NO_MORE_DOCS}
     * if no document {@code >= target} exists. Implementations without block data treat the
     * whole list as one block.
     */
    int advanceShallow(int target);

    /**
     * Upper bound on {@code scorer} over every posting in the block found by the last
     * {@link #advanceShallow(int)}: exact when the block's impacts (the Pareto frontier of
     * (tf, docLen) pairs) are stored.
     */
    double blockMaxScore(ImpactScorer scorer);

    /** Upper bound on {@code scorer} over the whole postings list. */
    double maxScore(ImpactScorer scorer);
}
