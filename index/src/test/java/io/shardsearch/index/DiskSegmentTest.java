package io.shardsearch.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.shardsearch.analysis.EnglishAnalyzer;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiskSegmentTest {

    @TempDir
    Path tmp;

    private MemoryIndex mem(List<IndexDocument> docs) {
        MemoryIndex m = new MemoryIndex(new EnglishAnalyzer());
        docs.forEach(m::add);
        return m;
    }

    /** Every term's postings, freqs and positions must survive a write/read cycle exactly. */
    static void assertSameIndex(SegmentReader expected, SegmentReader actual) {
        assertEquals(expected.docCount(), actual.docCount());
        assertEquals(expected.totalTokens(), actual.totalTokens());
        assertEquals(expected.termCount(), actual.termCount());
        for (int d = 0; d < expected.docCount(); d++) {
            assertEquals(expected.docLength(d), actual.docLength(d));
            assertEquals(expected.globalId(d), actual.globalId(d));
            assertEquals(expected.document(d), actual.document(d));
        }
        Iterator<String> te = expected.terms();
        Iterator<String> ta = actual.terms();
        while (te.hasNext()) {
            String t = te.next();
            assertEquals(t, ta.next());
            TermInfo ie = expected.termInfo(t);
            TermInfo ia = actual.termInfo(t);
            assertEquals(ie.docFreq(), ia.docFreq(), t);
            assertEquals(ie.totalTermFreq(), ia.totalTermFreq(), t);
            assertEquals(ie.maxTf(), ia.maxTf(), t);
            assertEquals(ie.minDocLen(), ia.minDocLen(), t);
            PostingsEnum pe = expected.postings(t, ie, true);
            PostingsEnum pa = actual.postings(t, ia, true);
            for (int d = pe.nextDoc(); d != PostingsEnum.NO_MORE_DOCS; d = pe.nextDoc()) {
                assertEquals(d, pa.nextDoc(), t);
                assertEquals(pe.freq(), pa.freq(), t);
                for (int i = 0; i < pe.freq(); i++) {
                    assertEquals(pe.nextPosition(), pa.nextPosition(), t);
                }
            }
            assertEquals(PostingsEnum.NO_MORE_DOCS, pa.nextDoc());
        }
    }

    @Test
    void writeThenReadIsLossless() throws IOException {
        MemoryIndex m = mem(TestDocs.random(1, 2000, 3000, 120));
        SegmentWriter.write(m, tmp, "_0");
        DiskSegment d = DiskSegment.open(tmp.resolve("_0"));
        assertSameIndex(m, d);
        assertNull(d.termInfo("nonexistent"));
    }

    @Test
    void advanceUsesSkipsAndMatchesLinearScan() throws IOException {
        MemoryIndex m = mem(TestDocs.random(2, 5000, 200, 60));
        SegmentWriter.write(m, tmp, "_0");
        DiskSegment d = DiskSegment.open(tmp.resolve("_0"));
        Random rnd = new Random(3);
        int checked = 0;
        for (Iterator<String> it = d.terms(); it.hasNext(); ) {
            String t = it.next();
            TermInfo ti = d.termInfo(t);
            if (ti.docFreq() < 300) {
                continue;
            }
            assertTrue(ti.skipOffset() >= 0, "long list should have skip data");
            // random increasing targets, sometimes reading positions in between
            PostingsEnum skipping = d.postings(t, ti, true);
            PostingsEnum linear = m.postings(t, m.termInfo(t), true);
            int target = 0;
            while (true) {
                target += 1 + rnd.nextInt(200);
                int a = skipping.advance(target);
                int b = linear.advance(target);
                assertEquals(b, a, t + " target " + target);
                if (a == PostingsEnum.NO_MORE_DOCS) {
                    break;
                }
                assertEquals(linear.freq(), skipping.freq());
                if (rnd.nextBoolean()) {
                    for (int i = 0; i < linear.freq(); i++) {
                        assertEquals(linear.nextPosition(), skipping.nextPosition());
                    }
                }
                target = a;
                checked++;
            }
        }
        assertTrue(checked > 100);
    }

    @Test
    void blockBoundsCoverEveryPostingInTheirBlock() throws IOException {
        MemoryIndex m = mem(TestDocs.random(9, 4000, 150, 80));
        SegmentWriter.write(m, tmp, "_0");
        DiskSegment d = DiskSegment.open(tmp.resolve("_0"));
        Random rnd = new Random(10);
        int blocksChecked = 0;
        for (Iterator<String> it = d.terms(); it.hasNext(); ) {
            String t = it.next();
            TermInfo ti = d.termInfo(t);
            if (ti.docFreq() <= SegmentFormat.SKIP_INTERVAL) {
                continue;
            }
            // collect all postings once
            List<int[]> all = new ArrayList<>();
            PostingsEnum pe = d.postings(t, ti, false);
            for (int doc = pe.nextDoc(); doc != PostingsEnum.NO_MORE_DOCS; doc = pe.nextDoc()) {
                all.add(new int[]{doc, pe.freq(), d.docLength(doc)});
            }
            PostingsEnum shallow = d.postings(t, ti, false);
            ImpactScorer bm25ish = (tf, dl) -> tf / (tf + 0.3 + 0.9 * dl / 50.0);
            double listMax = shallow.maxScore(bm25ish);
            for (int[] p : all) {
                assertTrue(bm25ish.score(p[1], p[2]) <= listMax + 1e-12, t);
            }
            for (int trial = 0; trial < 20; trial++) {
                int target = rnd.nextInt(all.get(all.size() - 1)[0] + 2);
                int last = shallow.advanceShallow(target);
                double blockMax = shallow.blockMaxScore(bm25ish);
                double seen = 0;
                for (int[] p : all) {
                    if (p[0] >= target && p[0] <= last) {
                        double sc = bm25ish.score(p[1], p[2]);
                        assertTrue(sc <= blockMax + 1e-12, t);
                        seen = Math.max(seen, sc);
                    }
                }
                assertTrue(blockMax <= listMax + 1e-12);
                boolean exists = all.stream().anyMatch(p -> p[0] >= target);
                assertEquals(!exists, last == PostingsEnum.NO_MORE_DOCS, t + " target " + target);
                if (exists) {
                    int first = all.stream().filter(p -> p[0] >= target).findFirst().get()[0];
                    assertTrue(last >= first, "block must contain the first doc >= target");
                }
                blocksChecked++;
            }
        }
        assertTrue(blocksChecked > 50);
    }

    @Test
    void detectsCorruption() throws IOException {
        SegmentWriter.write(mem(TestDocs.random(4, 300, 500, 50)), tmp, "_0");
        Path f = tmp.resolve("_0").resolve(SegmentFormat.DOCS);
        try (RandomAccessFile raf = new RandomAccessFile(f.toFile(), "rw")) {
            raf.seek(raf.length() / 2);
            int b = raf.read();
            raf.seek(raf.length() / 2);
            raf.write(b ^ 0x55);
        }
        DiskSegment.CorruptIndexException e = assertThrows(DiskSegment.CorruptIndexException.class,
                () -> DiskSegment.open(tmp.resolve("_0")));
        assertTrue(e.getMessage().contains("checksum"), e.getMessage());
    }

    @Test
    void rejectsTruncationAndMissingMeta() throws IOException {
        SegmentWriter.write(mem(TestDocs.random(5, 100, 100, 20)), tmp, "_0");
        Path f = tmp.resolve("_0").resolve(SegmentFormat.STORE);
        byte[] b = Files.readAllBytes(f);
        Files.write(f, java.util.Arrays.copyOf(b, b.length - 1));
        assertThrows(DiskSegment.CorruptIndexException.class, () -> DiskSegment.open(tmp.resolve("_0"), false));
        Files.delete(tmp.resolve("_0").resolve(SegmentFormat.META));
        assertThrows(DiskSegment.CorruptIndexException.class, () -> DiskSegment.open(tmp.resolve("_0")));
    }

    @Test
    void rejectsUnknownVersion() throws IOException {
        SegmentWriter.write(mem(TestDocs.random(6, 10, 10, 5)), tmp, "_0");
        Path meta = tmp.resolve("_0").resolve(SegmentFormat.META);
        byte[] b = Files.readAllBytes(meta);
        b[7] = 99; // version int, low byte
        // fix up the footer so only the version check can fail
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(b, 0, b.length - 8);
        java.nio.ByteBuffer.wrap(b, b.length - 8, 8).putLong(crc.getValue());
        Files.write(meta, b);
        DiskSegment.CorruptIndexException e = assertThrows(DiskSegment.CorruptIndexException.class,
                () -> DiskSegment.open(tmp.resolve("_0")));
        assertTrue(e.getMessage().contains("version"), e.getMessage());
    }

    @Test
    void mergeEqualsSingleBuild() throws IOException {
        List<IndexDocument> docs = TestDocs.random(7, 3000, 1500, 80);
        List<DiskSegment> parts = new ArrayList<>();
        for (int p = 0; p < 4; p++) {
            MemoryIndex m = mem(docs.subList(p * 750, (p + 1) * 750));
            SegmentWriter.write(m, tmp, "_p" + p);
            parts.add(DiskSegment.open(tmp.resolve("_p" + p)));
        }
        SegmentMerger.merge(parts, tmp, "_merged");
        DiskSegment merged = DiskSegment.open(tmp.resolve("_merged"));
        assertSameIndex(mem(docs), merged);
    }

    @Test
    void indexWriterProducesManifestAndMerges() throws IOException {
        List<IndexDocument> docs = TestDocs.random(8, 4000, 2000, 60);
        Path dir = tmp.resolve("idx");
        IndexWriter.Config cfg = IndexWriter.Config.defaults().withRamBufferMb(1).withMergeFactor(3).withMaxFinalSegments(2);
        try (IndexWriter w = new IndexWriter(dir, new EnglishAnalyzer(), cfg)) {
            for (IndexDocument d : docs) {
                w.addDocument(d);
            }
            assertTrue(w.liveSegments().size() >= 1);
        }
        try (Index idx = Index.open(dir)) {
            assertEquals(4000, idx.docCount());
            assertEquals(4000, idx.manifest().docs());
            assertTrue(idx.segments().size() <= 2, "force-merged to at most 2 segments");
            // no orphan segment directories left behind
            try (var s = Files.list(dir)) {
                assertEquals(idx.segments().size() + 1, s.count());
            }
        }
    }
}
