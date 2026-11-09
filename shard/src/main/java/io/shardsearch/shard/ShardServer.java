package io.shardsearch.shard;

import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.shardsearch.index.Index;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * A shard replica process: opens (or first downloads from S3) one shard's index and serves it
 * over gRPC.
 *
 * <pre>
 *   shard --index segments/shard-0 --port 7000 [--replica-id r0]
 *   shard --s3 s3://bucket/prefix/shard-0 --cache /var/lib/shardsearch --port 7000
 *   fault injection: [--inject-delay-ms 200 --inject-delay-prob 0.5] [--inject-fail-prob 0.1]
 * </pre>
 */
public final class ShardServer implements AutoCloseable {

    private final Server server;
    private final ShardSearchService service;
    private final ShardGrpcService grpc;
    private final FaultInjector faults;
    private final ExecutorService executor;

    public ShardServer(ShardSearchService service, int port, FaultInjector faults, int threads) throws IOException {
        this.service = service;
        this.faults = faults;
        this.grpc = new ShardGrpcService(service, faults);
        this.executor = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "shard-" + service.shardId() + "-worker");
            t.setDaemon(true);
            return t;
        });
        this.server = NettyServerBuilder.forPort(port)
                .executor(executor)
                .addService(grpc)
                .build()
                .start();
    }

    public int port() {
        return server.getPort();
    }

    public FaultInjector faults() {
        return faults;
    }

    public ShardSearchService service() {
        return service;
    }

    public long searchesServed() {
        return grpc.searches();
    }

    /** Abrupt stop, like a crashed process: in-flight calls fail. */
    public void kill() {
        server.shutdownNow();
        executor.shutdownNow();
    }

    @Override
    public void close() {
        server.shutdown();
        try {
            server.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        server.shutdownNow();
        executor.shutdownNow();
    }

    public void awaitTermination() throws InterruptedException {
        server.awaitTermination();
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> o = new LinkedHashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            o.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        int port = Integer.parseInt(o.getOrDefault("port", "7000"));
        String replicaId = o.getOrDefault("replica-id", InetAddress.getLocalHost().getHostName() + ":" + port);
        boolean verify = !Boolean.parseBoolean(o.getOrDefault("no-verify", "false"));
        Path indexDir;
        long t0 = System.nanoTime();
        if (o.containsKey("s3")) {
            S3SegmentStore.S3Location loc = S3SegmentStore.S3Location.parse(o.get("s3"));
            Path cache = Path.of(o.getOrDefault("cache", System.getProperty("java.io.tmpdir") + "/shardsearch"));
            String shardName = Path.of(loc.prefix()).getFileName().toString();
            indexDir = cache.resolve(shardName);
            try (S3SegmentStore store = new S3SegmentStore()) {
                long bytes = store.download(loc, indexDir);
                System.out.printf("downloaded %,d bytes from %s in %.1f s%n", bytes, o.get("s3"), (System.nanoTime() - t0) / 1e9);
            }
        } else if (o.containsKey("index")) {
            indexDir = Path.of(o.get("index"));
        } else {
            System.err.println("need --index <dir> or --s3 s3://bucket/prefix/shard-N");
            System.exit(2);
            return;
        }
        Index index = Index.open(indexDir, verify);
        ShardSearchService service = new ShardSearchService(index, replicaId);
        FaultInjector faults = new FaultInjector();
        if (o.containsKey("inject-delay-ms")) {
            faults.setDelay(Long.parseLong(o.get("inject-delay-ms")), Double.parseDouble(o.getOrDefault("inject-delay-prob", "1.0")));
        }
        if (o.containsKey("inject-fail-prob")) {
            faults.setFailProbability(Double.parseDouble(o.get("inject-fail-prob")));
        }
        int threads = Integer.parseInt(o.getOrDefault("threads", Integer.toString(Runtime.getRuntime().availableProcessors() * 2)));
        ShardServer server = new ShardServer(service, port, faults, threads);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        System.out.printf("READY shard=%d/%d replica=%s port=%d docs=%,d segments=%d faults=[%s] startup=%.1fs%n",
                service.shardId(), index.manifest().shards(), replicaId, server.port(), index.docCount(),
                index.segments().size(), faults, (System.nanoTime() - t0) / 1e9);
        server.awaitTermination();
    }
}
