package io.shardsearch.broker;

import io.shardsearch.analysis.EnglishAnalyzer;
import io.shardsearch.index.Index;
import io.shardsearch.index.IndexDocument;
import io.shardsearch.ingest.Indexer;
import io.shardsearch.shard.FaultInjector;
import io.shardsearch.shard.ShardSearchService;
import io.shardsearch.shard.ShardServer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;

/** Builds small sharded indexes and runs real gRPC shard servers on ephemeral ports. */
final class TestCluster implements AutoCloseable {

    static final String[] WORDS = ("alpha bravo charlie delta echo foxtrot golf hotel india juliet kilo lima mike "
            + "november oscar papa quebec romeo sierra tango uniform victor whiskey xray yankee zulu apple banana "
            + "cherry grape lemon mango melon olive peach pear plum river mountain forest ocean desert island "
            + "valley city village castle bridge tower garden market school temple museum harbor station").split(" ");

    static List<IndexDocument> corpus(long seed, int n) {
        Random rnd = new Random(seed);
        List<IndexDocument> docs = new ArrayList<>();
        for (int d = 0; d < n; d++) {
            StringBuilder sb = new StringBuilder();
            int len = 5 + rnd.nextInt(80);
            for (int i = 0; i < len; i++) {
                double u = rnd.nextDouble();
                sb.append(WORDS[(int) (u * u * WORDS.length)]).append(i % 9 == 8 ? ". " : " ");
            }
            docs.add(new IndexDocument(1000L + d * 3L, "Doc " + d + " " + WORDS[rnd.nextInt(WORDS.length)], sb.toString()));
        }
        return docs;
    }

    static String randomQuery(Random rnd) {
        StringBuilder q = new StringBuilder();
        int n = 1 + rnd.nextInt(3);
        for (int i = 0; i < n; i++) {
            q.append(WORDS[rnd.nextInt(WORDS.length)]).append(' ');
        }
        if (rnd.nextInt(5) == 0) {
            q.append('"').append(WORDS[rnd.nextInt(10)]).append(' ').append(WORDS[rnd.nextInt(10)]).append('"');
        }
        return q.toString();
    }

    static void build(List<IndexDocument> docs, Path out, int shards) throws Exception {
        Indexer.run(docs.iterator(), out, shards, 2, 4, 1, new EnglishAnalyzer());
    }

    final List<List<ShardServer>> servers = new ArrayList<>(); // [shard][replica]

    /** Starts {@code replicas} gRPC servers for every shard-N under {@code root}. */
    TestCluster(Path root, int shards, int replicas) throws Exception {
        for (int s = 0; s < shards; s++) {
            List<ShardServer> reps = new ArrayList<>();
            for (int r = 0; r < replicas; r++) {
                Index idx = Index.open(Indexer.shardDir(root, s));
                ShardSearchService svc = new ShardSearchService(idx, "s" + s + "r" + r);
                reps.add(new ShardServer(svc, 0, new FaultInjector(), 8));
            }
            servers.add(reps);
        }
    }

    List<ReplicaSet> grpcReplicaSets(ReplicaSet.Config cfg) {
        List<ReplicaSet> out = new ArrayList<>();
        for (int s = 0; s < servers.size(); s++) {
            List<ShardClient> clients = new ArrayList<>();
            for (ShardServer srv : servers.get(s)) {
                clients.add(new GrpcShardClient("localhost:" + srv.port()));
            }
            out.add(new ReplicaSet(s, clients, cfg));
        }
        return out;
    }

    static List<ReplicaSet> localReplicaSets(Path root, int shards) throws Exception {
        List<ReplicaSet> out = new ArrayList<>();
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        for (int s = 0; s < shards; s++) {
            ShardSearchService svc = new ShardSearchService(Index.open(Indexer.shardDir(root, s)), "local" + s);
            out.add(new ReplicaSet(s, List.of(new LocalShardClient(svc, exec)), ReplicaSet.Config.defaults()));
        }
        return out;
    }

    @Override
    public void close() {
        servers.forEach(l -> l.forEach(ShardServer::close));
    }
}
