package io.shardsearch.broker;

import io.shardsearch.proto.FetchRequest;
import io.shardsearch.proto.FetchResponse;
import io.shardsearch.proto.HealthResponse;
import io.shardsearch.proto.ShardSearchRequest;
import io.shardsearch.proto.ShardSearchResponse;
import io.shardsearch.proto.TermStatsRequest;
import io.shardsearch.proto.TermStatsResponse;
import java.util.concurrent.CompletableFuture;

/**
 * A connection to one shard replica. Hides the transport: gRPC to a remote server, or a direct
 * call into an in-process shard for single-node mode and tests. All calls are asynchronous and
 * fail (rather than hang) once {@code timeoutMillis} passes.
 */
public interface ShardClient extends AutoCloseable {

    /** Address or name of the replica, for logs and responses. */
    String id();

    CompletableFuture<ShardSearchResponse> search(ShardSearchRequest request, long timeoutMillis);

    CompletableFuture<TermStatsResponse> termStats(TermStatsRequest request, long timeoutMillis);

    CompletableFuture<HealthResponse> health(long timeoutMillis);

    CompletableFuture<FetchResponse> fetch(FetchRequest request, long timeoutMillis);

    CompletableFuture<io.shardsearch.proto.SuggestResponse> suggest(io.shardsearch.proto.SuggestRequest request,
                                                                     long timeoutMillis);

    @Override
    void close();
}
