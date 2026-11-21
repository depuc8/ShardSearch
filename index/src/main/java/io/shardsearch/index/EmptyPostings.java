package io.shardsearch.index;

/** Postings of a term that does not occur. */
public final class EmptyPostings implements PostingsEnum {

    public static final EmptyPostings INSTANCE = new EmptyPostings();

    private EmptyPostings() {
    }

    @Override
    public int docID() {
        return NO_MORE_DOCS;
    }

    @Override
    public int nextDoc() {
        return NO_MORE_DOCS;
    }

    @Override
    public int advance(int target) {
        return NO_MORE_DOCS;
    }

    @Override
    public int freq() {
        return 0;
    }

    @Override
    public int nextPosition() {
        throw new IllegalStateException("no positions");
    }

    @Override
    public int cost() {
        return 0;
    }

    @Override
    public int advanceShallow(int target) {
        return NO_MORE_DOCS;
    }

    @Override
    public double blockMaxScore(ImpactScorer scorer) {
        return 0;
    }

    @Override
    public double maxScore(ImpactScorer scorer) {
        return 0;
    }
}
