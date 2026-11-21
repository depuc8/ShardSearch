package io.shardsearch.index;

import io.shardsearch.index.store.IndexOutput;
import io.shardsearch.index.store.VByte;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.Deflater;

/**
 * Writes one immutable segment. Documents are added in local docID order; then terms are added
 * in sorted order, each with its postings in increasing docID order. {@link #finish()} writes
 * the checksummed meta file that makes the segment visible.
 */
public final class SegmentWriter implements Closeable {

    private final Path dir;
    private final String name;
    private final String analyzerId;
    private final IndexOutput docOut;
    private final IndexOutput posOut;
    private final IndexOutput skipOut;
    private final IndexOutput dictOut;
    private final IndexOutput lenOut;
    private final IndexOutput idOut;
    private final IndexOutput storeOut;
    private final IndexOutput storeIdxOut;
    private final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
    private final byte[] deflateBuf = new byte[1 << 16];

    private int docCount;
    private long totalTokens;
    private int termCount;
    private String lastTerm;

    // per-term state
    private String term;
    private long termDocStart;
    private long termPosStart;
    private int df;
    private long ttf;
    private int maxTf;
    private int minDocLen;
    private int prevDoc;
    private final int[] blockTf = new int[SegmentFormat.SKIP_INTERVAL];
    private final int[] blockDl = new int[SegmentFormat.SKIP_INTERVAL];
    private int blockSize;
    private final ByteArrayOutputStream skipBuf = new ByteArrayOutputStream();
    private final ByteArrayOutputStream impactBuf = new ByteArrayOutputStream();

    public SegmentWriter(Path parent, String name, String analyzerId) throws IOException {
        this.dir = parent.resolve(name);
        this.name = name;
        this.analyzerId = analyzerId;
        Files.createDirectories(dir);
        docOut = new IndexOutput(dir.resolve(SegmentFormat.DOCS));
        posOut = new IndexOutput(dir.resolve(SegmentFormat.POSITIONS));
        skipOut = new IndexOutput(dir.resolve(SegmentFormat.SKIPS));
        dictOut = new IndexOutput(dir.resolve(SegmentFormat.DICT));
        lenOut = new IndexOutput(dir.resolve(SegmentFormat.DOC_LENGTHS));
        idOut = new IndexOutput(dir.resolve(SegmentFormat.GLOBAL_IDS));
        storeOut = new IndexOutput(dir.resolve(SegmentFormat.STORE));
        storeIdxOut = new IndexOutput(dir.resolve(SegmentFormat.STORE_INDEX));
    }

    public Path directory() {
        return dir;
    }

    /** Adds the next document's per-doc data; it gets local docID {@code docCount()-1}. */
    public void addDocument(long globalId, int docLength, String title, String text) throws IOException {
        byte[] raw = (title + '\0' + text).getBytes(StandardCharsets.UTF_8);
        deflater.reset();
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length / 2 + 16);
        while (!deflater.finished()) {
            int n = deflater.deflate(deflateBuf);
            out.write(deflateBuf, 0, n);
        }
        byte[] c = out.toByteArray();
        addRawDocument(globalId, docLength, c, 0, c.length);
    }

    /** Adds a document whose stored fields are already compressed (used by merging). */
    public void addRawDocument(long globalId, int docLength, byte[] compressed, int off, int len) throws IOException {
        storeIdxOut.writeLong(storeOut.length());
        storeOut.writeBytes(compressed, off, len);
        lenOut.writeInt(docLength);
        idOut.writeLong(globalId);
        totalTokens += docLength;
        docCount++;
    }

    public int docCount() {
        return docCount;
    }

    public void startTerm(String t) {
        if (lastTerm != null && lastTerm.compareTo(t) >= 0) {
            throw new IllegalStateException("terms out of order: " + lastTerm + " >= " + t);
        }
        term = t;
        termDocStart = docOut.length();
        termPosStart = posOut.length();
        df = 0;
        ttf = 0;
        maxTf = 0;
        minDocLen = Integer.MAX_VALUE;
        prevDoc = 0;
        blockSize = 0;
        skipBuf.reset();
        impactBuf.reset();
    }

    /** Adds one posting of the current term. */
    public void addPosting(int doc, int freq, int[] positions, int posOff, int docLength) throws IOException {
        if (df > 0 && doc <= prevDoc) {
            throw new IllegalStateException("docs out of order for term " + term);
        }
        int gap = doc - prevDoc;
        if (freq == 1) {
            docOut.writeVInt((gap << 1) | 1);
        } else {
            docOut.writeVInt(gap << 1);
            docOut.writeVInt(freq);
        }
        int prevPos = 0;
        for (int i = 0; i < freq; i++) {
            int p = positions[posOff + i];
            posOut.writeVInt(p - prevPos);
            prevPos = p;
        }
        prevDoc = doc;
        df++;
        ttf += freq;
        maxTf = Math.max(maxTf, freq);
        minDocLen = Math.min(minDocLen, docLength);
        blockTf[blockSize] = freq;
        blockDl[blockSize] = docLength;
        blockSize++;
        if (df % SegmentFormat.SKIP_INTERVAL == 0) {
            writeSkipEntry(doc, docOut.length() - termDocStart, posOut.length() - termPosStart);
        }
    }

    private void writeSkipEntry(int lastDoc, long docOff, long posOff) {
        int impactOff = impactBuf.size();
        int count = writeImpacts();
        writeInt(skipBuf, lastDoc);
        writeLong(skipBuf, docOff);
        writeLong(skipBuf, posOff);
        writeInt(skipBuf, impactOff);
        writeInt(skipBuf, count);
        blockSize = 0;
    }

    /**
     * Writes the block's impacts: the Pareto frontier of (tf, docLen) pairs, i.e. every pair not
     * dominated by another with higher-or-equal tf and lower-or-equal length. Any scorer that
     * grows with tf and shrinks with length peaks on one of them, so the maximum over this short
     * list is the block's exact max score. Returns the number of pairs.
     */
    private int writeImpacts() {
        Integer[] idx = new Integer[blockSize];
        for (int i = 0; i < blockSize; i++) {
            idx[i] = i;
        }
        java.util.Arrays.sort(idx, (a, b) -> blockTf[a] != blockTf[b] ? Integer.compare(blockTf[b], blockTf[a])
                : Integer.compare(blockDl[a], blockDl[b]));
        int minDl = Integer.MAX_VALUE;
        int count = 0;
        for (int i : idx) {
            if (blockDl[i] < minDl) {
                minDl = blockDl[i];
                VByte.write(impactBuf, blockTf[i]);
                VByte.write(impactBuf, blockDl[i]);
                count++;
            }
        }
        return count;
    }

    private static void writeInt(ByteArrayOutputStream o, int v) {
        for (int s = 24; s >= 0; s -= 8) {
            o.write(v >>> s);
        }
    }

    private static void writeLong(ByteArrayOutputStream o, long v) {
        for (int s = 56; s >= 0; s -= 8) {
            o.write((int) (v >>> s));
        }
    }

    public void finishTerm() throws IOException {
        if (df == 0) {
            throw new IllegalStateException("term without postings: " + term);
        }
        long skipOffset = -1;
        // lists that fit in one block need no skip data: the term-level maxTf/minDocLen bound it
        if (df > SegmentFormat.SKIP_INTERVAL) {
            if (df % SegmentFormat.SKIP_INTERVAL != 0) {
                writeSkipEntry(prevDoc, docOut.length() - termDocStart, posOut.length() - termPosStart);
            }
            skipOffset = skipOut.length();
            byte[] s = skipBuf.toByteArray();
            skipOut.writeBytes(s, 0, s.length);
            byte[] im = impactBuf.toByteArray();
            skipOut.writeBytes(im, 0, im.length);
        }
        dictOut.writeString(term);
        dictOut.writeVInt(df);
        dictOut.writeVLong(ttf);
        dictOut.writeVInt(maxTf);
        dictOut.writeVInt(minDocLen);
        dictOut.writeVLong(termDocStart);
        dictOut.writeVLong(termPosStart);
        dictOut.writeVLong(skipOffset + 1);
        termCount++;
        lastTerm = term;
        term = null;
    }

    /** Closes all data files and writes the meta file; returns the finished segment's info. */
    public SegmentInfo finish() throws IOException {
        storeIdxOut.writeLong(storeOut.length());
        IndexOutput[] outs = {docOut, posOut, skipOut, dictOut, lenOut, idOut, storeOut, storeIdxOut};
        long[] lengths = new long[outs.length];
        long[] crcs = new long[outs.length];
        for (int i = 0; i < outs.length; i++) {
            crcs[i] = outs[i].checksum();
            lengths[i] = outs[i].length();
            outs[i].close();
        }
        deflater.end();
        Path tmp = dir.resolve(SegmentFormat.META + ".tmp");
        try (IndexOutput meta = new IndexOutput(tmp)) {
            meta.writeInt(SegmentFormat.MAGIC);
            meta.writeInt(SegmentFormat.VERSION);
            meta.writeString(analyzerId);
            meta.writeVInt(docCount);
            meta.writeVLong(totalTokens);
            meta.writeVInt(termCount);
            meta.writeVInt(outs.length);
            for (int i = 0; i < outs.length; i++) {
                meta.writeString(SegmentFormat.DATA_FILES[i]);
                meta.writeVLong(lengths[i]);
                meta.writeVLong(crcs[i]);
            }
            meta.writeLong(meta.checksum());
        }
        Files.move(tmp, dir.resolve(SegmentFormat.META), StandardCopyOption.ATOMIC_MOVE);
        long bytes = 0;
        for (long l : lengths) {
            bytes += l;
        }
        return new SegmentInfo(name, docCount, totalTokens, termCount, bytes);
    }

    @Override
    public void close() throws IOException {
        for (IndexOutput o : new IndexOutput[]{docOut, posOut, skipOut, dictOut, lenOut, idOut, storeOut, storeIdxOut}) {
            o.close();
        }
        deflater.end();
    }

    /** Flushes a whole in-memory buffer as one segment. */
    public static SegmentInfo write(MemoryIndex mem, Path parent, String name) throws IOException {
        try (SegmentWriter w = new SegmentWriter(parent, name, mem.analyzerId())) {
            for (int d = 0; d < mem.docCount(); d++) {
                IndexDocument doc = mem.document(d);
                w.addDocument(doc.globalId(), mem.docLength(d), doc.title(), doc.text());
            }
            for (String t : mem.sortedTerms()) {
                MemoryIndex.TermBuffer tb = mem.termBuffer(t);
                w.startTerm(t);
                int posOff = 0;
                for (int i = 0; i < tb.docs.size; i++) {
                    int doc = tb.docs.a[i];
                    int f = tb.freqs.a[i];
                    w.addPosting(doc, f, tb.positions.a, posOff, mem.docLength(doc));
                    posOff += f;
                }
                w.finishTerm();
            }
            return w.finish();
        }
    }
}
