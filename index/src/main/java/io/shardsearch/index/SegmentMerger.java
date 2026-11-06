package io.shardsearch.index;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Merges several segments into one. Documents are concatenated in segment order (segment i's
 * docs get docBase[i] added), so each postings list stays sorted. Terms are combined with a
 * k-way merge over the sorted dictionaries; stored documents are copied still compressed.
 * Cost is linear in the total size of the inputs.
 */
public final class SegmentMerger {

    private SegmentMerger() {
    }

    public static SegmentInfo merge(List<DiskSegment> inputs, Path parent, String name) throws IOException {
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("nothing to merge");
        }
        String analyzerId = inputs.get(0).analyzerId();
        for (DiskSegment s : inputs) {
            if (!s.analyzerId().equals(analyzerId)) {
                throw new IllegalArgumentException("cannot merge segments built with different analyzers: "
                        + analyzerId + " vs " + s.analyzerId());
            }
        }
        int[] docBase = new int[inputs.size()];
        int base = 0;
        for (int i = 0; i < inputs.size(); i++) {
            docBase[i] = base;
            base += inputs.get(i).docCount();
        }
        int[] mergedLengths = new int[base];

        try (SegmentWriter w = new SegmentWriter(parent, name, analyzerId)) {
            for (int i = 0; i < inputs.size(); i++) {
                DiskSegment s = inputs.get(i);
                for (int d = 0; d < s.docCount(); d++) {
                    byte[] raw = s.rawStored(d);
                    w.addRawDocument(s.globalId(d), s.docLength(d), raw, 0, raw.length);
                    mergedLengths[docBase[i] + d] = s.docLength(d);
                }
            }

            // k-way merge of sorted dictionaries
            record Cursor(int seg, int ord, String term) {
            }
            PriorityQueue<Cursor> pq = new PriorityQueue<>((a, b) -> {
                int c = a.term.compareTo(b.term);
                return c != 0 ? c : Integer.compare(a.seg, b.seg);
            });
            for (int i = 0; i < inputs.size(); i++) {
                if (inputs.get(i).termCount() > 0) {
                    pq.add(new Cursor(i, 0, inputs.get(i).termAt(0)));
                }
            }
            int[] positions = new int[64];
            while (!pq.isEmpty()) {
                String term = pq.peek().term;
                w.startTerm(term);
                // segments come out in increasing seg order for equal terms, keeping docIDs sorted
                while (!pq.isEmpty() && pq.peek().term.equals(term)) {
                    Cursor c = pq.poll();
                    DiskSegment s = inputs.get(c.seg);
                    PostingsEnum pe = s.postings(term, s.termInfo(term), true);
                    for (int d = pe.nextDoc(); d != PostingsEnum.NO_MORE_DOCS; d = pe.nextDoc()) {
                        int f = pe.freq();
                        if (positions.length < f) {
                            positions = new int[Math.max(f, positions.length * 2)];
                        }
                        for (int j = 0; j < f; j++) {
                            positions[j] = pe.nextPosition();
                        }
                        int nd = docBase[c.seg] + d;
                        w.addPosting(nd, f, positions, 0, mergedLengths[nd]);
                    }
                    int next = c.ord + 1;
                    if (next < s.termCount()) {
                        pq.add(new Cursor(c.seg, next, s.termAt(next)));
                    }
                }
                w.finishTerm();
            }
            return w.finish();
        }
    }
}
