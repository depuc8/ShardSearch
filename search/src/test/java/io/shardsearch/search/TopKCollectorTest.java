package io.shardsearch.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class TopKCollectorTest {

    @Test
    void keepsBestKWithIdTieBreak() {
        Random rnd = new Random(1);
        for (int trial = 0; trial < 200; trial++) {
            int k = 1 + rnd.nextInt(20);
            int n = rnd.nextInt(300);
            TopKCollector c = new TopKCollector(k);
            List<ScoredDoc> all = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                double score = rnd.nextInt(10); // many ties on purpose
                long id = rnd.nextInt(1_000_000);
                all.add(new ScoredDoc(id, score, 0, i));
                c.offer(score, id, 0, i);
            }
            all.sort(ScoredDoc.BEST_FIRST);
            List<ScoredDoc> expected = all.subList(0, Math.min(k, n));
            List<ScoredDoc> got = c.results();
            assertEquals(expected.size(), got.size());
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i).score(), got.get(i).score());
                assertEquals(expected.get(i).globalId(), got.get(i).globalId());
            }
        }
    }
}
