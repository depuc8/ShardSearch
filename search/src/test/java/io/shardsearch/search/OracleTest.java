package io.shardsearch.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.shardsearch.analysis.Analyzer;
import io.shardsearch.analysis.EnglishAnalyzer;
import io.shardsearch.index.IndexDocument;
import io.shardsearch.index.MemoryIndex;
import io.shardsearch.index.SegmentReader;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The engine's top k must equal the brute-force oracle's top k, scores included, on thousands of
 * random queries.
 */
class OracleTest {

    static final Analyzer ANALYZER = new EnglishAnalyzer();
    static final Scorer SCORER = new Bm25Scorer();

    /** Compares engine and oracle on {@code queries} random queries; returns how many had hits. */
    static int assertMatchesOracle(RandomCorpus corpus, List<? extends SegmentReader> segments, int queries, int k) {
        IndexSearcher searcher = new IndexSearcher(segments, SCORER);
        BruteForceSearcher oracle = new BruteForceSearcher(corpus.docs, ANALYZER, SCORER);
        QueryParser parser = new QueryParser(ANALYZER);
        int nonEmpty = 0;
        for (int i = 0; i < queries; i++) {
            String raw = corpus.randomQuery();
            Query q = parser.parse(raw, corpus.randomOperator(), i % 2 == 1);
            List<ScoredDoc> expected = oracle.search(q, k);
            for (IndexSearcher.Mode mode : IndexSearcher.Mode.values()) {
                TopDocs got = searcher.search(q, k, searcher.localStatistics(), mode);
                assertSameRanking(expected, got.hits(), () -> mode + " query #" + q + " raw=" + raw);
            }
            if (!expected.isEmpty()) {
                nonEmpty++;
            }
        }
        return nonEmpty;
    }

    static void assertSameRanking(List<ScoredDoc> expected, List<ScoredDoc> actual, java.util.function.Supplier<String> msg) {
        assertEquals(ids(expected), ids(actual), msg);
        for (int j = 0; j < expected.size(); j++) {
            assertEquals(expected.get(j).score(), actual.get(j).score(), 0.0, msg);
        }
    }

    static List<Long> ids(List<ScoredDoc> hits) {
        List<Long> out = new ArrayList<>();
        for (ScoredDoc h : hits) {
            out.add(h.globalId());
        }
        return out;
    }

    static MemoryIndex memoryIndex(List<IndexDocument> docs) {
        MemoryIndex mem = new MemoryIndex(ANALYZER);
        docs.forEach(mem::add);
        return mem;
    }

    @Test
    void inMemoryIndexMatchesOracle() {
        RandomCorpus corpus = new RandomCorpus(42, 400, 600, 80);
        int nonEmpty = assertMatchesOracle(corpus, List.of(memoryIndex(corpus.docs)), 2000, 10);
        assertTrue(nonEmpty > 1000, "most random queries should match something, got " + nonEmpty);
    }

    @Test
    void multipleInMemorySegmentsMatchOracle() {
        RandomCorpus corpus = new RandomCorpus(7, 300, 500, 60);
        List<MemoryIndex> segs = new ArrayList<>();
        for (int s = 0; s < 4; s++) {
            segs.add(new MemoryIndex(ANALYZER, "m" + s));
        }
        for (int i = 0; i < corpus.docs.size(); i++) {
            segs.get(i % 4).add(corpus.docs.get(i));
        }
        assertMatchesOracle(corpus, segs, 1000, 10);
    }

    @Test
    void largeKReturnsAllMatchesInOrder() {
        RandomCorpus corpus = new RandomCorpus(3, 200, 200, 40);
        assertMatchesOracle(corpus, List.of(memoryIndex(corpus.docs)), 300, 1000);
    }

    @Test
    void wandScoresFewerDocumentsThanExhaustive() {
        RandomCorpus corpus = new RandomCorpus(11, 500, 3000, 100);
        IndexSearcher searcher = new IndexSearcher(List.of(memoryIndex(corpus.docs)), SCORER);
        QueryParser parser = new QueryParser(ANALYZER);
        long ex = 0;
        long wand = 0;
        for (int i = 0; i < 300; i++) {
            Query q = parser.parse(corpus.randomQuery().replace("\"", ""), Operator.OR);
            ex += searcher.search(q, 10, searcher.localStatistics(), IndexSearcher.Mode.EXHAUSTIVE).matched();
            wand += searcher.search(q, 10, searcher.localStatistics(), IndexSearcher.Mode.WAND).matched();
        }
        assertTrue(wand < ex, "WAND fully scored " + wand + " docs vs exhaustive " + ex);
    }
}
