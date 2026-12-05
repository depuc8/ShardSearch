package io.shardsearch.broker;

import io.shardsearch.proto.FetchRequest;
import io.shardsearch.proto.FetchResponse;
import io.shardsearch.proto.HealthResponse;
import io.shardsearch.proto.ShardSearchRequest;
import io.shardsearch.proto.ShardSearchResponse;
import io.shardsearch.proto.TermStatsRequest;
import io.shardsearch.proto.TermStatsResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * The replicas serving one shard, and how the broker picks among them.
 *
 * <ul>
 *   <li><b>Selection:</b> round-robin over replicas currently marked healthy; unhealthy ones are
 *       tried last, so a shard whose replicas are all marked down still gets a chance.</li>
 *   <li><b>Failover:</b> if an attempt fails (connection refused, server killed mid-call, error)
 *       or exceeds the per-attempt timeout, the next replica is tried with whatever time is left
 *       before the query deadline. The last candidate gets all the remaining time.</li>
 *   <li><b>Hedging</b> (optional): if the first attempt has not answered after
 *       {@code hedgeAfterMillis}, a second copy goes to another replica and the first answer
 *       wins, which cuts the tail caused by one slow replica (Dean and Barroso, "The Tail at
 *       Scale").</li>
 *   <li><b>Health:</b> failed calls mark a replica down at once; {@link HealthChecker} pings
 *       every replica in the background and marks it up again when it answers.</li>
 * </ul>
 */
public final class ReplicaSet implements AutoCloseable {

    /** Replica selection settings. */
    public record Config(long attemptTimeoutMillis, long hedgeAfterMillis) {
        /** 300 ms per attempt before failing over, hedging off. */
        public static Config defaults() {
            return new Config(300, 0);
        }

        public Config withHedgeAfter(long ms) {
            return new Config(attemptTimeoutMillis, ms);
        }

        public Config withAttemptTimeout(long ms) {
            return new Config(ms, hedgeAfterMillis);
        }
    }

    /** Health view of one replica. */
    public record ReplicaState(String id, boolean healthy, int consecutiveFailures) {
    }

    static final class Replica {
        final ShardClient client;
        volatile boolean healthy = true;
        final AtomicInteger consecutiveFailures = new AtomicInteger();

        Replica(ShardClient client) {
            this.client = client;
        }

        void onSuccess() {
            consecutiveFailures.set(0);
            healthy = true;
        }

        void onFailure() {
            consecutiveFailures.incrementAndGet();
            healthy = false;
        }
    }

    private static final ScheduledExecutorService HEDGE_TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "hedge-timer");
        t.setDaemon(true);
        return t;
    });

    private final int shardId;
    private final List<Replica> replicas;
    private final Config config;
    private final AtomicInteger roundRobin = new AtomicInteger();
    private final AtomicLong failovers = new AtomicLong();
    private final AtomicLong hedges = new AtomicLong();

    public ReplicaSet(int shardId, List<ShardClient> clients, Config config) {
        if (clients.isEmpty()) {
            throw new IllegalArgumentException("shard " + shardId + " has no replicas");
        }
        this.shardId = shardId;
        this.config = config;
        List<Replica> rs = new ArrayList<>();
        for (ShardClient c : clients) {
            rs.add(new Replica(c));
        }
        this.replicas = List.copyOf(rs);
    }

    public ReplicaSet(int shardId, List<ShardClient> clients) {
        this(shardId, clients, Config.defaults());
    }

    public int shardId() {
        return shardId;
    }

    public List<ShardClient> replicas() {
        return replicas.stream().map(r -> r.client).toList();
    }

    public List<ReplicaState> states() {
        return replicas.stream().map(r -> new ReplicaState(r.client.id(), r.healthy, r.consecutiveFailures.get())).toList();
    }

    public long failovers() {
        return failovers.get();
    }

    public long hedges() {
        return hedges.get();
    }

    public CompletableFuture<ShardSearchResponse> search(ShardSearchRequest req, long timeoutMillis) {
        return call(c -> t -> c.search(req, t), timeoutMillis, config.hedgeAfterMillis());
    }

    public CompletableFuture<TermStatsResponse> termStats(TermStatsRequest req, long timeoutMillis) {
        return call(c -> t -> c.termStats(req, t), timeoutMillis, 0);
    }

    public CompletableFuture<FetchResponse> fetch(FetchRequest req, long timeoutMillis) {
        return call(c -> t -> c.fetch(req, t), timeoutMillis, config.hedgeAfterMillis());
    }

    public CompletableFuture<io.shardsearch.proto.SuggestResponse> suggest(io.shardsearch.proto.SuggestRequest req,
                                                                            long timeoutMillis) {
        return call(c -> t -> c.suggest(req, t), timeoutMillis, 0);
    }

    /** Pings every replica once; used by {@link HealthChecker}. */
    void checkHealth(long timeoutMillis) {
        for (Replica r : replicas) {
            r.client.health(timeoutMillis).whenComplete((HealthResponse h, Throwable e) -> {
                if (e == null && h.getServing() && h.getShardId() == shardId) {
                    r.onSuccess();
                } else {
                    r.healthy = false;
                }
            });
        }
    }

    /** Healthy replicas in round-robin order, then unhealthy ones as a last resort. */
    private List<Replica> candidates() {
        int n = replicas.size();
        int start = Math.floorMod(roundRobin.getAndIncrement(), n);
        List<Replica> healthy = new ArrayList<>(n);
        List<Replica> down = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Replica r = replicas.get((start + i) % n);
            (r.healthy ? healthy : down).add(r);
        }
        healthy.addAll(down);
        return healthy;
    }

    /** Runs a call with failover (and optional hedging) until one replica answers or time runs out. */
    private <T> CompletableFuture<T> call(Function<ShardClient, Function<Long, CompletableFuture<T>>> op,
                                          long timeoutMillis, long hedgeAfterMillis) {
        Attempts<T> a = new Attempts<>(candidates(), op, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis));
        a.launch();
        if (hedgeAfterMillis > 0 && replicas.size() > 1) {
            HEDGE_TIMER.schedule(() -> {
                if (!a.result.isDone() && a.launch()) {
                    hedges.incrementAndGet();
                }
            }, hedgeAfterMillis, TimeUnit.MILLISECONDS);
        }
        return a.result;
    }

    private final class Attempts<T> {
        final CompletableFuture<T> result = new CompletableFuture<>();
        final List<Replica> order;
        final Function<ShardClient, Function<Long, CompletableFuture<T>>> op;
        final long deadlineNanos;
        int next;
        int inflight;
        Throwable lastError;

        Attempts(List<Replica> order, Function<ShardClient, Function<Long, CompletableFuture<T>>> op, long deadlineNanos) {
            this.order = order;
            this.op = op;
            this.deadlineNanos = deadlineNanos;
        }

        /** Starts the next attempt; returns false if there was nothing left to try. */
        boolean launch() {
            Replica r;
            long budget;
            synchronized (this) {
                if (result.isDone()) {
                    return false;
                }
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (next >= order.size() || remaining <= 0) {
                    if (inflight == 0) {
                        result.completeExceptionally(lastError != null ? lastError
                                : new TimeoutException("shard " + shardId + ": no replica answered in time"));
                    }
                    return false;
                }
                boolean last = next == order.size() - 1;
                r = order.get(next++);
                if (next > 1) {
                    failovers.incrementAndGet();
                }
                inflight++;
                budget = last ? remaining : Math.min(remaining, config.attemptTimeoutMillis());
            }
            CompletableFuture<T> f;
            try {
                f = op.apply(r.client).apply(Math.max(1, budget));
            } catch (RuntimeException e) {
                f = CompletableFuture.failedFuture(e);
            }
            f.whenComplete((v, e) -> {
                if (e == null) {
                    r.onSuccess();
                    synchronized (this) {
                        inflight--;
                    }
                    result.complete(v);
                } else {
                    r.onFailure();
                    synchronized (this) {
                        inflight--;
                        lastError = e;
                    }
                    launch();
                }
            });
            return true;
        }
    }

    @Override
    public void close() {
        replicas.forEach(r -> r.client.close());
    }
}
