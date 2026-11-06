package io.shardsearch.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.shardsearch.index.DiskSegment;
import io.shardsearch.index.Index;
import io.shardsearch.index.IndexDocument;
import io.shardsearch.index.IndexWriter;
import io.shardsearch.index.SegmentMerger;
import io.shardsearch.index.SegmentWriter;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Search over on-disk segments: oracle equality, restart equality, merge equality. */
class DiskIndexSearchTest {

    @TempDir
    Path tmp;

    @Test
    void diskSegmentsMatchOracle() throws IOException {
        RandomCorpus corpus = new RandomCorpus(99, 400, 2500, 80);
        SegmentWriter.write(OracleTest.memoryIndex(corpus.docs), tmp, "_0");
        try (DiskSegment seg = DiskSegment.open(tmp.resolve("_0"))) {
            OracleTest.assertMatchesOracle(corpus, List.of(seg), 2000, 10);
        }
    }

    @Test
    void multiSegmentIndexFromWriterMatchesOracle() throws IOException {
        RandomCorpus corpus = new RandomCorpus(5, 300, 3000, 60);
        Path dir = tmp.resolve("idx");
        IndexWriter.Config cfg = IndexWriter.Config.defaults().withRamBufferMb(1).withMaxFinalSegments(0);
        try (IndexWriter w = new IndexWriter(dir, OracleTest.ANALYZER, cfg)) {
            for (IndexDocument d : corpus.docs) {
                w.addDocument(d);
            }
        }
        try (Index idx = Index.open(dir)) {
            org.junit.jupiter.api.Assertions.assertTrue(idx.segments().size() > 1, "want several segments");
            OracleTest.assertMatchesOracle(corpus, idx.segments(), 1000, 10);
        }
    }

    @Test
    void reopenAfterRestartGivesIdenticalResults() throws IOException {
        RandomCorpus corpus = new RandomCorpus(17, 300, 2000, 60);
        Path dir = tmp.resolve("idx");
        try (IndexWriter w = new IndexWriter(dir, OracleTest.ANALYZER, IndexWriter.Config.defaults().withRamBufferMb(1))) {
            for (IndexDocument d : corpus.docs) {
                w.addDocument(d);
            }
        }
        List<String> queries = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            queries.add(corpus.randomQuery());
        }
        QueryParser parser = new QueryParser(OracleTest.ANALYZER);
        List<List<ScoredDoc>> before = new ArrayList<>();
        try (Index idx = Index.open(dir)) {
            IndexSearcher s = new IndexSearcher(idx.segments(), OracleTest.SCORER);
            for (String q : queries) {
                before.add(s.search(parser.parse(q, Operator.OR), 10).hits());
            }
        }
        // "restart": a fresh open of the same files
        try (Index idx = Index.open(dir)) {
            IndexSearcher s = new IndexSearcher(idx.segments(), OracleTest.SCORER);
            for (int i = 0; i < queries.size(); i++) {
                List<ScoredDoc> after = s.search(parser.parse(queries.get(i), Operator.OR), 10).hits();
                OracleTest.assertSameRanking(before.get(i), after, () -> "restart changed results");
            }
        }
    }

    @Test
    void resultsIdenticalBeforeAndAfterMerge() throws IOException {
        RandomCorpus corpus = new RandomCorpus(23, 300, 2400, 60);
        List<DiskSegment> parts = new ArrayList<>();
        for (int p = 0; p < 6; p++) {
            SegmentWriter.write(OracleTest.memoryIndex(corpus.docs.subList(p * 400, (p + 1) * 400)), tmp, "_p" + p);
            parts.add(DiskSegment.open(tmp.resolve("_p" + p)));
        }
        SegmentMerger.merge(parts, tmp, "_m");
        DiskSegment merged = DiskSegment.open(tmp.resolve("_m"));
        IndexSearcher before = new IndexSearcher(parts, OracleTest.SCORER);
        IndexSearcher after = new IndexSearcher(List.of(merged), OracleTest.SCORER);
        QueryParser parser = new QueryParser(OracleTest.ANALYZER);
        for (int i = 0; i < 1000; i++) {
            Query q = parser.parse(corpus.randomQuery(), corpus.randomOperator());
            OracleTest.assertSameRanking(before.search(q, 10).hits(), after.search(q, 10).hits(), q::toString);
        }
        assertEquals(2400, merged.docCount());
    }
}
