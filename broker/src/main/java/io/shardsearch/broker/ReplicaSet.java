package io.shardsearch.broker;

import io.shardsearch.proto.ShardSearchRequest;
import io.shardsearch.proto.ShardSearchResponse;
import io.shardsearch.proto.TermStatsRequest;
import io.shardsearch.proto.TermStatsResponse;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** The replicas serving one shard. */
public final class ReplicaSet implements AutoCloseable {

    private final int shardId;
    private final List<ShardClient> replicas;

    /** Replica selection settings (filled in with failover and hedging). */
    public record Config() {
        public static Config defaults() {
            return new Config();
        }
    }

    public ReplicaSet(int shardId, List<ShardClient> replicas, Config config) {
        this(shardId, replicas);
    }

    public ReplicaSet(int shardId, List<ShardClient> replicas) {
        if (replicas.isEmpty()) {
            throw new IllegalArgumentException("shard " + shardId + " has no replicas");
        }
        this.shardId = shardId;
        this.replicas = List.copyOf(replicas);
    }

    public int shardId() {
        return shardId;
    }

    public List<ShardClient> replicas() {
        return replicas;
    }

    /** Health view of one replica. */
    public record ReplicaState(String id, boolean healthy, int consecutiveFailures) {
    }

    public List<ReplicaState> states() {
        return replicas.stream().map(r -> new ReplicaState(r.id(), true, 0)).toList();
    }

    public CompletableFuture<ShardSearchResponse> search(ShardSearchRequest req, long timeoutMillis) {
        return replicas.get(0).search(req, timeoutMillis);
    }

    public CompletableFuture<TermStatsResponse> termStats(TermStatsRequest req, long timeoutMillis) {
        return replicas.get(0).termStats(req, timeoutMillis);
    }

    @Override
    public void close() {
        replicas.forEach(ShardClient::close);
    }
}
