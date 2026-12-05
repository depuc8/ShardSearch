package io.shardsearch.broker;

import io.shardsearch.proto.FetchRequest;
import io.shardsearch.proto.FetchResponse;
import io.shardsearch.proto.HealthResponse;
import io.shardsearch.proto.ShardSearchRequest;
import io.shardsearch.proto.ShardSearchResponse;
import io.shardsearch.proto.TermStatsRequest;
import io.shardsearch.proto.TermStatsResponse;
import io.shardsearch.shard.ShardSearchService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/** Calls an in-process {@link ShardSearchService} on an executor: single-node mode, no network. */
public final class LocalShardClient implements ShardClient {

    private final ShardSearchService service;
    private final ExecutorService executor;

    public LocalShardClient(ShardSearchService service, ExecutorService executor) {
        this.service = service;
        this.executor = executor;
    }

    @Override
    public String id() {
        return "local:" + service.replicaId();
    }

    @Override
    public CompletableFuture<ShardSearchResponse> search(ShardSearchRequest request, long timeoutMillis) {
        return CompletableFuture.supplyAsync(() -> service.search(request), executor)
                .orTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public CompletableFuture<TermStatsResponse> termStats(TermStatsRequest request, long timeoutMillis) {
        return CompletableFuture.supplyAsync(() -> service.termStats(request), executor)
                .orTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public CompletableFuture<HealthResponse> health(long timeoutMillis) {
        return CompletableFuture.completedFuture(service.health());
    }

    @Override
    public CompletableFuture<FetchResponse> fetch(FetchRequest request, long timeoutMillis) {
        return CompletableFuture.supplyAsync(() -> service.fetch(request), executor)
                .orTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public CompletableFuture<io.shardsearch.proto.SuggestResponse> suggest(io.shardsearch.proto.SuggestRequest request,
                                                                            long timeoutMillis) {
        return CompletableFuture.supplyAsync(() -> service.suggest(request), executor)
                .orTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
    }
}
