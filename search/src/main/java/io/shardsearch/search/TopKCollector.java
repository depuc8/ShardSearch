package io.shardsearch.search;

import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the best k documents seen so far in a binary min-heap of size k whose root is the worst
 * kept document. Each offer is O(log k), so n candidates cost O(n log k), and memory is O(k).
 *
 * <p>Hand-rolled over parallel primitive arrays rather than {@code PriorityQueue<ScoredDoc>} to
 * avoid an allocation per candidate on the hot path.
 */
public final class TopKCollector {

    private final int k;
    private final double[] scores;
    private final long[] ids;
    private final int[] segs;
    private final int[] docs;
    private int size;
    private long offered;

    public TopKCollector(int k) {
        if (k <= 0) {
            throw new IllegalArgumentException("k must be positive");
        }
        this.k = k;
        scores = new double[k];
        ids = new long[k];
        segs = new int[k];
        docs = new int[k];
    }

    public boolean isFull() {
        return size == k;
    }

    /** Score of the worst kept document; -infinity until the heap is full. */
    public double threshold() {
        return size == k ? scores[0] : Double.NEGATIVE_INFINITY;
    }

    /** Would a document with this score and id enter the heap? */
    public boolean competitive(double score, long id) {
        return size < k || ScoredDoc.better(score, id, scores[0], ids[0]);
    }

    public long offered() {
        return offered;
    }

    public void offer(double score, long globalId, int segment, int doc) {
        offered++;
        if (size < k) {
            int i = size++;
            set(i, score, globalId, segment, doc);
            siftUp(i);
        } else if (ScoredDoc.better(score, globalId, scores[0], ids[0])) {
            set(0, score, globalId, segment, doc);
            siftDown(0);
        }
    }

    /** Drains the heap into a best-first list. */
    public List<ScoredDoc> results() {
        List<ScoredDoc> out = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            out.add(new ScoredDoc(ids[i], scores[i], segs[i], docs[i]));
        }
        out.sort(ScoredDoc.BEST_FIRST);
        return out;
    }

    // heap ordering: "worse" docs closer to the root
    private boolean worse(int a, int b) {
        return ScoredDoc.better(scores[b], ids[b], scores[a], ids[a]);
    }

    private void siftUp(int i) {
        while (i > 0) {
            int p = (i - 1) >>> 1;
            if (worse(i, p)) {
                swap(i, p);
                i = p;
            } else {
                break;
            }
        }
    }

    private void siftDown(int i) {
        while (true) {
            int l = 2 * i + 1;
            if (l >= size) {
                return;
            }
            int r = l + 1;
            int w = (r < size && worse(r, l)) ? r : l;
            if (worse(w, i)) {
                swap(i, w);
                i = w;
            } else {
                return;
            }
        }
    }

    private void set(int i, double s, long id, int seg, int doc) {
        scores[i] = s;
        ids[i] = id;
        segs[i] = seg;
        docs[i] = doc;
    }

    private void swap(int a, int b) {
        double s = scores[a];
        scores[a] = scores[b];
        scores[b] = s;
        long id = ids[a];
        ids[a] = ids[b];
        ids[b] = id;
        int x = segs[a];
        segs[a] = segs[b];
        segs[b] = x;
        x = docs[a];
        docs[a] = docs[b];
        docs[b] = x;
    }
}
