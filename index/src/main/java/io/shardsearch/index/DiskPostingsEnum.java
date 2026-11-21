package io.shardsearch.index;

import io.shardsearch.index.store.MMapInput;

/**
 * Streams one term's postings straight out of the memory-mapped files, decoding gap +
 * variable-byte values as it goes. Never materialises the list.
 *
 * <p>Skip entries (one per block of 128 documents) are read into small arrays the first time
 * they are needed. {@link #advance(int)} binary-searches them to jump whole blocks, then scans
 * inside the block; {@link #advanceShallow(int)} finds a block's score bound without decoding
 * anything. Positions are decoded lazily: if the caller never asks for them, the positions of
 * passed documents are skipped in bulk only when positions are next requested.
 */
final class DiskPostingsEnum implements PostingsEnum {

    private static final int B = SegmentFormat.SKIP_INTERVAL;

    private final MMapInput.Cursor docs;
    private final MMapInput.Cursor pos;
    private final MMapInput skipIn;
    private final long termDocStart;
    private final long termPosStart;
    private final long skipStart;
    private final int skipEntries;
    private final int df;
    private final int termMaxTf;
    private final int termMinDocLen;
    private final boolean withPositions;

    private int read;        // number of postings decoded so far
    private int doc = -1;
    private int freq;

    // skip data, loaded lazily
    private int[] skipLastDoc;
    private long[] skipDocOff;
    private long[] skipPosOff;
    private int[] impactStart;  // per block, index into impactTf/impactDl
    private int[] impactTf;
    private int[] impactDl;
    private int shallowBlock;   // block found by the last advanceShallow, -1 = whole list
    private ImpactScorer cachedScorer;
    private int cachedBlock = -2;
    private double cachedBlockMax;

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
        this.df = info.docFreq();
        this.skipEntries = info.skipOffset() < 0 ? 0 : (df + B - 1) / B;
        this.termMaxTf = info.maxTf();
        this.termMinDocLen = info.minDocLen();
        this.withPositions = withPositions;
        this.shallowBlock = -1;
    }

    private void loadSkips() {
        if (skipLastDoc != null || skipEntries == 0) {
            return;
        }
        int n = skipEntries;
        skipLastDoc = new int[n];
        skipDocOff = new long[n];
        skipPosOff = new long[n];
        impactStart = new int[n + 1];
        int[] off = new int[n];
        MMapInput.Cursor c = skipIn.cursor(skipStart);
        int total = 0;
        for (int i = 0; i < n; i++) {
            skipLastDoc[i] = c.readInt();
            skipDocOff[i] = c.readLong();
            skipPosOff[i] = c.readLong();
            off[i] = c.readInt();
            impactStart[i] = total;
            total += c.readInt();
        }
        impactStart[n] = total;
        impactTf = new int[total];
        impactDl = new int[total];
        long blob = skipStart + (long) n * SegmentFormat.SKIP_ENTRY_BYTES;
        for (int i = 0; i < n; i++) {
            c.seek(blob + off[i]);
            for (int j = impactStart[i]; j < impactStart[i + 1]; j++) {
                impactTf[j] = c.readVInt();
                impactDl[j] = c.readVInt();
            }
        }
    }

    /** First block index {@code >= from} whose last doc is {@code >= target}, or skipEntries. */
    private int blockFor(int target, int from) {
        int lo = from;
        int hi = skipEntries - 1;
        int ans = skipEntries;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (skipLastDoc[mid] >= target) {
                ans = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        return ans;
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
        if (skipEntries > 0 && target > doc) {
            loadSkips();
            int curBlock = read / B; // block holding the next undecoded posting
            int blk = blockFor(target, Math.min(curBlock, skipEntries - 1));
            if (blk >= skipEntries) {
                read = df;
                return doc = NO_MORE_DOCS; // every remaining doc is < target
            }
            if (blk > curBlock) {
                // jump to the end of block blk-1: the next decoded posting is the first of block blk
                int prev = blk - 1;
                doc = skipLastDoc[prev];
                docs.seek(termDocStart + skipDocOff[prev]);
                if (withPositions) {
                    pos.seek(termPosStart + skipPosOff[prev]);
                    pendingPositions = 0;
                    posLeftInDoc = 0;
                }
                read = blk * B;
            }
        }
        int d = doc;
        while (d < target) {
            d = nextDoc();
        }
        return d;
    }

    @Override
    public int advanceShallow(int target) {
        if (skipEntries == 0) {
            shallowBlock = -1;
            return target <= NO_MORE_DOCS - 1 ? NO_MORE_DOCS - 1 : NO_MORE_DOCS;
        }
        loadSkips();
        int b = shallowBlock;
        // fast path: target still inside the current block
        if (b >= 0 && target <= skipLastDoc[b] && (b == 0 || target > skipLastDoc[b - 1])) {
            return skipLastDoc[b];
        }
        int blk = blockFor(target, b >= 0 && target > skipLastDoc[b] ? b + 1 : 0);
        if (blk >= skipEntries) {
            shallowBlock = skipEntries - 1;
            return NO_MORE_DOCS;
        }
        shallowBlock = blk;
        return skipLastDoc[blk];
    }

    @Override
    public double blockMaxScore(ImpactScorer scorer) {
        if (shallowBlock < 0) {
            return scorer.score(termMaxTf, termMinDocLen);
        }
        if (cachedBlock == shallowBlock && cachedScorer == scorer) {
            return cachedBlockMax;
        }
        double max = 0;
        for (int j = impactStart[shallowBlock]; j < impactStart[shallowBlock + 1]; j++) {
            max = Math.max(max, scorer.score(impactTf[j], impactDl[j]));
        }
        cachedScorer = scorer;
        cachedBlock = shallowBlock;
        cachedBlockMax = max;
        return max;
    }

    @Override
    public double maxScore(ImpactScorer scorer) {
        if (skipEntries == 0) {
            return scorer.score(termMaxTf, termMinDocLen);
        }
        loadSkips();
        double max = 0;
        for (int j = 0; j < impactTf.length; j++) {
            max = Math.max(max, scorer.score(impactTf[j], impactDl[j]));
        }
        return max;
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
