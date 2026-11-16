package io.shardsearch.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.shardsearch.index.IndexDocument;
import io.shardsearch.shard.ShardServer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.HdrHistogram.Histogram;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** M4 done-when: killing any one server under load causes zero failed queries. */
class FailureTest {

    @TempDir
    static Path tmp;
    static Path index;

    @BeforeAll
    static void buildIndex() throws Exception {
        List<IndexDocument> docs = TestCluster.corpus(3, 4000);
        index = tmp.resolve("idx");
        TestCluster.build(docs, index, 2);
    }

    /** Load-test result. */
    record Load(long ok, long failed, long partial, Histogram latencyMicros) {
    }

    /** Runs {@code threads} closed-loop clients for {@code millis}; {@code midway} runs halfway through. */
    static Load runLoad(Broker broker, int threads, long millis, Runnable midway) throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong ok = new AtomicLong();
        AtomicLong failed = new AtomicLong();
        AtomicLong partial = new AtomicLong();
        Histogram h = new org.HdrHistogram.ConcurrentHistogram(TimeUnit.SECONDS.toMicros(30), 3);
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int seed = t;
            fs.add(ex.submit(() -> {
                Random rnd = new Random(seed);
                while (!stop.get()) {
                    long t0 = System.nanoTime();
                    try {
                        SearchResponse r = broker.search(SearchRequest.of(TestCluster.randomQuery(rnd)).withCache(false));
                        (r.partial() ? partial : ok).incrementAndGet();
                    } catch (RuntimeException e) {
                        failed.incrementAndGet();
                    }
                    h.recordValue(Math.min((System.nanoTime() - t0) / 1000, TimeUnit.SECONDS.toMicros(30)));
                }
            }));
        }
        Thread.sleep(millis / 2);
        if (midway != null) {
            midway.run();
        }
        Thread.sleep(millis / 2);
        stop.set(true);
        for (Future<?> f : fs) {
            f.get();
        }
        ex.shutdown();
        return new Load(ok.get(), failed.get(), partial.get(), h);
    }

    static String describe(Load l) {
        return String.format("ok=%d failed=%d partial=%d p50=%.1fms p99=%.1fms max=%.1fms", l.ok, l.failed, l.partial,
                l.latencyMicros.getValueAtPercentile(50) / 1000.0, l.latencyMicros.getValueAtPercentile(99) / 1000.0,
                l.latencyMicros.getMaxValue() / 1000.0);
    }

    @Test
    void killingAnyOneReplicaUnderLoadFailsNoQueries() throws Exception {
        for (int victimShard = 0; victimShard < 2; victimShard++) {
            for (int victimReplica = 0; victimReplica < 2; victimReplica++) {
                try (TestCluster cluster = new TestCluster(index, 2, 2);
                     Broker broker = new Broker(cluster.grpcReplicaSets(ReplicaSet.Config.defaults()),
                             Broker.Config.defaults().withCacheEntries(0)).startHealthChecks(200)) {
                    ShardServer victim = cluster.servers.get(victimShard).get(victimReplica);
                    Load l = runLoad(broker, 8, 2000, victim::kill);
                    System.out.printf("kill shard %d replica %d: %s%n", victimShard, victimReplica, describe(l));
                    assertEquals(0, l.failed, "failed queries");
                    assertEquals(0, l.partial, "partial results");
                    assertTrue(l.ok > 100, "load ran");
                }
            }
        }
    }

    @Test
    void killingBothReplicasOfAShardGivesPartialResultsNotErrors() throws Exception {
        try (TestCluster cluster = new TestCluster(index, 2, 2);
             Broker broker = new Broker(cluster.grpcReplicaSets(ReplicaSet.Config.defaults()),
                     Broker.Config.defaults().withCacheEntries(0).withTimeout(1000)).startHealthChecks(200)) {
            cluster.servers.get(1).forEach(ShardServer::kill);
            Random rnd = new Random(1);
            for (int i = 0; i < 200; i++) {
                long t0 = System.nanoTime();
                SearchResponse r = broker.search(SearchRequest.of(TestCluster.randomQuery(rnd)).withCache(false));
                long ms = (System.nanoTime() - t0) / 1_000_000;
                assertTrue(r.partial());
                assertEquals(List.of(1), r.failedShards());
                assertTrue(r.results().stream().allMatch(x -> x.shard() == 0));
                assertTrue(ms < 1500, "never hangs: took " + ms + " ms");
            }
        }
    }

    @Test
    void slowReplicaIsBoundedByAttemptTimeoutAndHedging() throws Exception {
        for (long hedge : new long[]{0, 20}) {
            try (TestCluster cluster = new TestCluster(index, 2, 2);
                 Broker broker = new Broker(cluster.grpcReplicaSets(new ReplicaSet.Config(100, hedge)),
                         Broker.Config.defaults().withCacheEntries(0).withTimeout(1000)).startHealthChecks(100)) {
                // health pings are not delayed, so the slow replica is marked healthy again every
                // 100 ms and keeps receiving traffic: the broker must keep absorbing its slowness
                cluster.servers.get(0).get(0).faults().setDelay(2000, 1.0);
                Load l = runLoad(broker, 4, 2000, null);
                System.out.printf("slow replica, hedge=%dms: %s%n", hedge, describe(l));
                assertEquals(0, l.failed);
                assertEquals(0, l.partial);
                assertTrue(l.latencyMicros.getValueAtPercentile(99) < 400_000,
                        "p99 bounded well below the 2 s injected delay");
            }
        }
    }

    @Test
    void recoveredReplicaIsMarkedHealthyAgain() throws Exception {
        try (TestCluster cluster = new TestCluster(index, 1, 2);
             Broker broker = new Broker(cluster.grpcReplicaSets(ReplicaSet.Config.defaults()),
                     Broker.Config.defaults().withCacheEntries(0)).startHealthChecks(100)) {
            ReplicaSet rs = broker.shards().get(0);
            cluster.servers.get(0).get(0).faults().setFailProbability(1.0);
            for (int i = 0; i < 10; i++) {
                assertTrue(!broker.search(SearchRequest.of("alpha").withCache(false)).partial());
            }
            cluster.servers.get(0).get(0).faults().clear();
            Thread.sleep(400);
            assertTrue(rs.states().stream().allMatch(ReplicaSet.ReplicaState::healthy), rs.states().toString());
        }
    }
}
