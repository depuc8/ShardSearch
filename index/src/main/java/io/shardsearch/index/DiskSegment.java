package io.shardsearch.index;

import io.shardsearch.index.store.MMapInput;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Iterator;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * A memory-mapped, immutable on-disk segment.
 *
 * <p>The term dictionary, document lengths and global ids are loaded onto the heap (term lookup
 * is a binary search over a sorted array, O(log V)); postings, positions, skips and stored
 * documents stay memory-mapped and are streamed on demand.
 */
public final class DiskSegment implements SegmentReader {

    private final Path dir;
    private final String name;
    private final String analyzerId;
    private final int docCount;
    private final long totalTokens;

    // term dictionary (parallel arrays, sorted by term)
    private final String[] terms;
    private final int[] df;
    private final long[] ttf;
    private final int[] maxTf;
    private final int[] minDocLen;
    private final long[] docsOff;
    private final long[] posOff;
    private final long[] skipOff;

    private final int[] docLengths;
    private final long[] globalIds;

    private final MMapInput docIn;
    private final MMapInput posIn;
    private final MMapInput skipIn;
    private final MMapInput storeIn;
    private final MMapInput storeIdxIn;
    private final long sizeBytes;

    private DiskSegment(Path dir, boolean verifyChecksums) throws IOException {
        this.dir = dir;
        this.name = dir.getFileName().toString();
        Path metaPath = dir.resolve(SegmentFormat.META);
        if (!Files.exists(metaPath)) {
            throw new CorruptIndexException("missing " + SegmentFormat.META + " in " + dir + " (incomplete segment)");
        }
        byte[] meta = Files.readAllBytes(metaPath);
        if (meta.length < 16) {
            throw new CorruptIndexException("truncated meta in " + dir);
        }
        CRC32 crc = new CRC32();
        crc.update(meta, 0, meta.length - 8);
        long footer = java.nio.ByteBuffer.wrap(meta, meta.length - 8, 8).getLong();
        if (crc.getValue() != footer) {
            throw new CorruptIndexException("meta checksum mismatch in " + dir);
        }
        MMapInput metaIn = new MMapInput(metaPath);
        MMapInput.Cursor m = metaIn.cursor(0);
        if (m.readInt() != SegmentFormat.MAGIC) {
            throw new CorruptIndexException("bad magic in " + dir);
        }
        int version = m.readInt();
        if (version != SegmentFormat.VERSION) {
            throw new CorruptIndexException("unsupported segment version " + version + " in " + dir
                    + " (this build reads version " + SegmentFormat.VERSION + ")");
        }
        analyzerId = m.readString();
        docCount = m.readVInt();
        totalTokens = m.readVLong();
        int termCount = m.readVInt();
        int files = m.readVInt();
        long total = 0;
        for (int i = 0; i < files; i++) {
            String f = m.readString();
            long len = m.readVLong();
            long sum = m.readVLong();
            Path p = dir.resolve(f);
            long actual = Files.size(p);
            if (actual != len) {
                throw new CorruptIndexException(f + " in " + dir + " has length " + actual + ", expected " + len);
            }
            if (verifyChecksums) {
                long c = new MMapInput(p).checksum();
                if (c != sum) {
                    throw new CorruptIndexException("checksum mismatch for " + f + " in " + dir);
                }
            }
            total += len;
        }
        sizeBytes = total;

        // dictionary
        terms = new String[termCount];
        df = new int[termCount];
        ttf = new long[termCount];
        maxTf = new int[termCount];
        minDocLen = new int[termCount];
        docsOff = new long[termCount];
        posOff = new long[termCount];
        skipOff = new long[termCount];
        MMapInput dictIn = new MMapInput(dir.resolve(SegmentFormat.DICT));
        MMapInput.Cursor d = dictIn.cursor(0);
        for (int i = 0; i < termCount; i++) {
            terms[i] = d.readString().intern();
            df[i] = d.readVInt();
            ttf[i] = d.readVLong();
            maxTf[i] = d.readVInt();
            minDocLen[i] = d.readVInt();
            docsOff[i] = d.readVLong();
            posOff[i] = d.readVLong();
            skipOff[i] = d.readVLong() - 1;
        }

        docLengths = new int[docCount];
        MMapInput lens = new MMapInput(dir.resolve(SegmentFormat.DOC_LENGTHS));
        for (int i = 0; i < docCount; i++) {
            docLengths[i] = lens.readInt(4L * i);
        }
        globalIds = new long[docCount];
        MMapInput ids = new MMapInput(dir.resolve(SegmentFormat.GLOBAL_IDS));
        for (int i = 0; i < docCount; i++) {
            globalIds[i] = ids.readLong(8L * i);
        }

        docIn = new MMapInput(dir.resolve(SegmentFormat.DOCS));
        posIn = new MMapInput(dir.resolve(SegmentFormat.POSITIONS));
        skipIn = new MMapInput(dir.resolve(SegmentFormat.SKIPS));
        storeIn = new MMapInput(dir.resolve(SegmentFormat.STORE));
        storeIdxIn = new MMapInput(dir.resolve(SegmentFormat.STORE_INDEX));
    }

    /** Opens a segment directory, verifying file lengths and (optionally) every file's CRC32. */
    public static DiskSegment open(Path dir, boolean verifyChecksums) throws IOException {
        return new DiskSegment(dir, verifyChecksums);
    }

    public static DiskSegment open(Path dir) throws IOException {
        return open(dir, true);
    }

    public Path directory() {
        return dir;
    }

    public long sizeBytes() {
        return sizeBytes;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public int docCount() {
        return docCount;
    }

    @Override
    public long totalTokens() {
        return totalTokens;
    }

    @Override
    public int termCount() {
        return terms.length;
    }

    @Override
    public String analyzerId() {
        return analyzerId;
    }

    /** Ordinal of a term in the sorted dictionary, or negative if absent. */
    public int termOrd(String term) {
        return Arrays.binarySearch(terms, term);
    }

    /** Terms starting with {@code prefix}, in sorted order, at most {@code limit} of them. O(log V + limit). */
    public java.util.List<String> termsWithPrefix(String prefix, int limit) {
        int i = termOrd(prefix);
        if (i < 0) {
            i = -i - 1;
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        for (; i < terms.length && out.size() < limit && terms[i].startsWith(prefix); i++) {
            out.add(terms[i]);
        }
        return out;
    }

    String termAt(int ord) {
        return terms[ord];
    }

    @Override
    public TermInfo termInfo(String term) {
        int i = termOrd(term);
        if (i < 0) {
            return null;
        }
        return new TermInfo(df[i], ttf[i], maxTf[i], minDocLen[i], docsOff[i], posOff[i], skipOff[i]);
    }

    @Override
    public PostingsEnum postings(String term, TermInfo info, boolean withPositions) {
        if (info == null) {
            return EmptyPostings.INSTANCE;
        }
        return new DiskPostingsEnum(docIn, posIn, skipIn, info, withPositions);
    }

    @Override
    public Iterator<String> terms() {
        return Arrays.asList(terms).iterator();
    }

    @Override
    public int docLength(int doc) {
        return docLengths[doc];
    }

    @Override
    public long globalId(int doc) {
        return globalIds[doc];
    }

    /** Compressed stored-fields bytes of a document (merging copies these without recompressing). */
    byte[] rawStored(int doc) {
        long start = storeIdxIn.readLong(8L * doc);
        long end = storeIdxIn.readLong(8L * (doc + 1));
        byte[] b = new byte[(int) (end - start)];
        storeIn.readBytes(start, b, 0, b.length);
        return b;
    }

    @Override
    public IndexDocument document(int doc) {
        byte[] c = rawStored(doc);
        Inflater inf = new Inflater();
        try {
            inf.setInput(c);
            ByteArrayOutputStream out = new ByteArrayOutputStream(c.length * 3);
            byte[] buf = new byte[8192];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) {
                    throw new CorruptIndexException("truncated stored document " + doc + " in " + name);
                }
                out.write(buf, 0, n);
            }
            String s = out.toString(StandardCharsets.UTF_8);
            int z = s.indexOf('\0');
            return new IndexDocument(globalIds[doc], s.substring(0, z), s.substring(z + 1));
        } catch (DataFormatException e) {
            throw new CorruptIndexException("bad stored document " + doc + " in " + name + ": " + e.getMessage());
        } finally {
            inf.end();
        }
    }

    @Override
    public String toString() {
        return "DiskSegment[" + name + ", docs=" + docCount + ", terms=" + terms.length + "]";
    }

    /** Thrown when segment files are missing, truncated, of an unknown version or fail a checksum. */
    public static final class CorruptIndexException extends RuntimeException {
        public CorruptIndexException(String msg) {
            super(msg);
        }
    }
}
