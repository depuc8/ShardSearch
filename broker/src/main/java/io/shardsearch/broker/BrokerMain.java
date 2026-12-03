package io.shardsearch.broker;

import io.shardsearch.index.Index;
import io.shardsearch.shard.ShardSearchService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * Starts the broker.
 *
 * <pre>
 *   Cluster mode (shards separated by ';', replicas of a shard by ','):
 *     broker --port 8080 --shards "h1:7000,h2:7000;h3:7001,h4:7001" [--timeout-ms 1000]
 *   Single-node mode (every shard-N directory opened in-process):
 *     broker --port 8080 --local segments/
 *   Options: --no-global-idf true, --cache-size 10000, --url-prefix https://en.wikipedia.org/?curid=
 *            --attempt-timeout-ms 300 (failover), --hedge-ms 0 (hedged requests off),
 *            --health-interval-ms 1000, --single-phase true (shards return snippets directly)
 *            --no-title-boost true (rank on body BM25 only)
 *            --cloudwatch-namespace ShardSearch [--cluster-name prod] (publish metrics every 60 s)
 * </pre>
 */
public final class BrokerMain {

    private BrokerMain() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> o = new LinkedHashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            o.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        Broker.Config cfg = new Broker.Config(
                Long.parseLong(o.getOrDefault("timeout-ms", "1000")),
                !Boolean.parseBoolean(o.getOrDefault("no-global-idf", "false")),
                Integer.parseInt(o.getOrDefault("cache-size", "10000")),
                o.getOrDefault("url-prefix", "https://simple.wikipedia.org/?curid="),
                !Boolean.parseBoolean(o.getOrDefault("single-phase", "false")),
                !Boolean.parseBoolean(o.getOrDefault("no-title-boost", "false")));
        ReplicaSet.Config rcfg = new ReplicaSet.Config(
                Long.parseLong(o.getOrDefault("attempt-timeout-ms", "300")),
                Long.parseLong(o.getOrDefault("hedge-ms", "0")));
        List<ReplicaSet> shards;
        if (o.containsKey("local")) {
            shards = openLocal(Path.of(o.get("local")));
        } else if (o.containsKey("shards")) {
            shards = connect(o.get("shards"), rcfg);
        } else {
            System.err.println("need --local <index-root> or --shards \"h:p,h:p;h:p,h:p\"");
            System.exit(2);
            return;
        }
        Broker broker = new Broker(shards, cfg).startHealthChecks(Long.parseLong(o.getOrDefault("health-interval-ms", "1000")));
        BrokerServer server = new BrokerServer(broker, Integer.parseInt(o.getOrDefault("port", "8080")));
        if (o.containsKey("cloudwatch-namespace")) {
            new CloudWatchReporter(broker, o.get("cloudwatch-namespace"), o.getOrDefault("cluster-name", "shardsearch"),
                    Long.parseLong(o.getOrDefault("cloudwatch-interval-s", "60")));
            System.out.println("publishing metrics to CloudWatch namespace " + o.get("cloudwatch-namespace"));
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            broker.close();
        }));
        System.out.printf("READY broker port=%d shards=%d replicas=%d timeout=%dms attempt=%dms hedge=%dms globalIdf=%s%n",
                server.port(), shards.size(), shards.stream().mapToInt(r -> r.replicas().size()).sum(),
                cfg.queryTimeoutMillis(), rcfg.attemptTimeoutMillis(), rcfg.hedgeAfterMillis(), cfg.globalIdf());
        Thread.currentThread().join();
    }

    /** Single node: open every shard-N under root in this process. */
    static List<ReplicaSet> openLocal(Path root) throws Exception {
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        List<ReplicaSet> out = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path d : dirs.filter(p -> p.getFileName().toString().startsWith("shard-")).sorted().toList()) {
                Index idx = Index.open(d);
                ShardSearchService svc = new ShardSearchService(idx, d.getFileName().toString());
                out.add(new ReplicaSet(svc.shardId(), List.of(new LocalShardClient(svc, exec))));
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("no shard-N directories under " + root);
        }
        return out;
    }

    /** Cluster: "a:1,b:1;c:2,d:2" -> shard 0 = {a:1, b:1}, shard 1 = {c:2, d:2}. */
    static List<ReplicaSet> connect(String spec, ReplicaSet.Config cfg) {
        List<ReplicaSet> out = new ArrayList<>();
        String[] groups = spec.split(";");
        for (int s = 0; s < groups.length; s++) {
            List<ShardClient> reps = new ArrayList<>();
            for (String target : groups[s].split(",")) {
                if (!target.isBlank()) {
                    reps.add(new GrpcShardClient(target.trim()));
                }
            }
            out.add(new ReplicaSet(s, reps, cfg));
        }
        return out;
    }
}
