package io.shardsearch.index;

import io.shardsearch.index.store.MMapInput;

/**
 * Streams one term's postings straight out of the memory-mapped files, decoding gap +
 * variable-byte values as it goes. Never materialises the list.
 *
 * <p>{@link #advance(int)} first consults the term's skip entries (one per 128 documents) to
 * jump whole blocks, then scans linearly inside the block. Positions are decoded lazily: if the
 * caller never asks for them, the positions of passed documents are skipped in bulk when (and
 * only when) positions are next requested.
 */
final class DiskPostingsEnum implements PostingsEnum {

    private final MMapInput.Cursor docs;
    private final MMapInput.Cursor pos;
    private final MMapInput skipIn;
    private final long termDocStart;
    private final long termPosStart;
    private final long skipStart;
    private final int skipEntries;
    private final int df;
    private final boolean withPositions;

    private int read;        // number of postings decoded so far
    private int doc = -1;
    private int freq;
    private int nextSkip;    // index of the next skip entry not yet passed

    // lazy positions state
    private long pendingPositions;  // positions of earlier docs not yet skipped
    private int posLeftInDoc;
    private int lastPos;

    DiskPostingsEnum(MMapInput docIn, MMapInput posIn, MMapInput skipIn, TermInfo info, boolean withPositions) {
        this.docs = docIn.cursor(info.docsOffset());
        this.pos = withPositions ? posIn.cursor(info.posOffset()) : null;
        this.skipIn = skipIn;
        this.termDocStart = info.docsOffset();
        this.termPosStart = info.posOffset();
        this.skipStart = info.skipOffset();
        this.skipEntries = info.skipOffset() < 0 ? 0 : info.docFreq() / SegmentFormat.SKIP_INTERVAL;
        this.df = info.docFreq();
        this.withPositions = withPositions;
    }

    @Override
    public int docID() {
        return doc;
    }

    @Override
    public int nextDoc() {
        if (read >= df) {
            return doc = NO_MORE_DOCS;
        }
        if (withPositions) {
            pendingPositions += posLeftInDoc;
        }
        int code = docs.readVInt();
        int base = doc < 0 ? 0 : doc;
        doc = base + (code >>> 1);
        freq = (code & 1) != 0 ? 1 : docs.readVInt();
        read++;
        posLeftInDoc = freq;
        lastPos = 0;
        return doc;
    }

    @Override
    public int advance(int target) {
        if (nextSkip < skipEntries) {
            // find the last skip entry whose block ends before target
            int lo = nextSkip;
            int hi = skipEntries - 1;
            int found = -1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (skipIn.readInt(skipStart + (long) mid * SegmentFormat.SKIP_ENTRY_BYTES) < target) {
                    found = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            if (found >= 0 && (found + 1) * SegmentFormat.SKIP_INTERVAL > read) {
                long e = skipStart + (long) found * SegmentFormat.SKIP_ENTRY_BYTES;
                doc = skipIn.readInt(e);
                docs.seek(termDocStart + skipIn.readLong(e + 4));
                if (withPositions) {
                    pos.seek(termPosStart + skipIn.readLong(e + 12));
                    pendingPositions = 0;
                    posLeftInDoc = 0;
                }
                read = (found + 1) * SegmentFormat.SKIP_INTERVAL;
                nextSkip = found + 1;
            }
        }
        int d = doc;
        while (d < target) {
            d = nextDoc();
        }
        return d;
    }

    @Override
    public int freq() {
        return freq;
    }

    @Override
    public int nextPosition() {
        if (!withPositions) {
            throw new IllegalStateException("postings opened without positions");
        }
        if (pendingPositions > 0) {
            long n = pendingPositions;
            while (n > Integer.MAX_VALUE) {
                pos.skipVInts(Integer.MAX_VALUE);
                n -= Integer.MAX_VALUE;
            }
            pos.skipVInts((int) n);
            pendingPositions = 0;
        }
        posLeftInDoc--;
        lastPos += pos.readVInt();
        return lastPos;
    }

    @Override
    public int cost() {
        return df;
    }
}
