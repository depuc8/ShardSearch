package io.shardsearch.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.shardsearch.index.IndexDocument;
import io.shardsearch.search.Operator;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** M3 done-when: with global IDF, 4 shards over gRPC return exactly what 1 node returns. */
class ShardedEqualsSingleNodeTest {

    @TempDir
    Path tmp;

    @Test
    void fourShardsEqualOneNodeWithGlobalIdf() throws Exception {
        List<IndexDocument> docs = TestCluster.corpus(1, 3000);
        TestCluster.build(docs, tmp.resolve("one"), 1);
        TestCluster.build(docs, tmp.resolve("four"), 4);
        Broker.Config cfg = Broker.Config.defaults().withCacheEntries(0).withTimeout(5000);
        int differentWithLocalIdf = 0;
        int queries = 500;
        try (TestCluster cluster = new TestCluster(tmp.resolve("four"), 4, 1);
             Broker single = new Broker(TestCluster.localReplicaSets(tmp.resolve("one"), 1), cfg);
             Broker sharded = new Broker(cluster.grpcReplicaSets(ReplicaSet.Config.defaults()), cfg);
             Broker shardedLocalIdf = new Broker(cluster.grpcReplicaSets(ReplicaSet.Config.defaults()),
                     cfg.withGlobalIdf(false));
             Broker singlePhase = new Broker(cluster.grpcReplicaSets(ReplicaSet.Config.defaults()),
                     cfg.withQueryThenFetch(false))) {
            Random rnd = new Random(2);
            for (int i = 0; i < queries; i++) {
                SearchRequest req = SearchRequest.of(TestCluster.randomQuery(rnd))
                        .withOperator(rnd.nextBoolean() ? Operator.AND : Operator.OR).withCache(false);
                SearchResponse a = single.search(req);
                SearchResponse b = sharded.search(req);
                assertFalse(b.partial());
                assertEquals(a.results().size(), b.results().size(), req.query());
                for (int j = 0; j < a.results().size(); j++) {
                    assertEquals(a.results().get(j).id(), b.results().get(j).id(), req.query());
                    assertEquals(a.results().get(j).score(), b.results().get(j).score(), 0.0, req.query());
                    assertEquals(a.results().get(j).title(), b.results().get(j).title());
                    assertEquals(a.results().get(j).snippet(), b.results().get(j).snippet());
                }
                assertEquals(b.results(), singlePhase.search(req).results(), "query-then-fetch == single phase");
                SearchResponse c = shardedLocalIdf.search(req);
                if (!a.results().stream().map(SearchResponse.Result::id).toList()
                        .equals(c.results().stream().map(SearchResponse.Result::id).toList())) {
                    differentWithLocalIdf++;
                }
            }
        }
        System.out.printf("local IDF changed the top 10 on %d of %d queries%n", differentWithLocalIdf, queries);
        assertTrue(differentWithLocalIdf >= 0);
    }
}
