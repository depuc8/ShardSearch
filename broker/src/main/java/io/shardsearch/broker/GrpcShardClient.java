package io.shardsearch.broker;

import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.shardsearch.proto.FetchRequest;
import io.shardsearch.proto.FetchResponse;
import io.shardsearch.proto.HealthRequest;
import io.shardsearch.proto.HealthResponse;
import io.shardsearch.proto.ShardSearchRequest;
import io.shardsearch.proto.ShardSearchResponse;
import io.shardsearch.proto.ShardServiceGrpc;
import io.shardsearch.proto.TermStatsRequest;
import io.shardsearch.proto.TermStatsResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** gRPC client for one remote shard replica; every call carries a deadline. */
public final class GrpcShardClient implements ShardClient {

    private final String target;
    private final ManagedChannel channel;
    private final ShardServiceGrpc.ShardServiceFutureStub stub;

    public GrpcShardClient(String target) {
        this.target = target;
        this.channel = NettyChannelBuilder.forTarget(target)
                .usePlaintext()
                .keepAliveTime(30, TimeUnit.SECONDS)
                .build();
        this.stub = ShardServiceGrpc.newFutureStub(channel);
    }

    @Override
    public String id() {
        return target;
    }

    @Override
    public CompletableFuture<ShardSearchResponse> search(ShardSearchRequest request, long timeoutMillis) {
        return toCompletable(stub.withDeadlineAfter(timeoutMillis, TimeUnit.MILLISECONDS).search(request));
    }

    @Override
    public CompletableFuture<TermStatsResponse> termStats(TermStatsRequest request, long timeoutMillis) {
        return toCompletable(stub.withDeadlineAfter(timeoutMillis, TimeUnit.MILLISECONDS).termStats(request));
    }

    @Override
    public CompletableFuture<HealthResponse> health(long timeoutMillis) {
        return toCompletable(stub.withDeadlineAfter(timeoutMillis, TimeUnit.MILLISECONDS)
                .health(HealthRequest.getDefaultInstance()));
    }

    @Override
    public CompletableFuture<FetchResponse> fetch(FetchRequest request, long timeoutMillis) {
        return toCompletable(stub.withDeadlineAfter(timeoutMillis, TimeUnit.MILLISECONDS).fetch(request));
    }

    @Override
    public CompletableFuture<io.shardsearch.proto.SuggestResponse> suggest(io.shardsearch.proto.SuggestRequest request,
                                                                            long timeoutMillis) {
        return toCompletable(stub.withDeadlineAfter(timeoutMillis, TimeUnit.MILLISECONDS).suggest(request));
    }

    private static <T> CompletableFuture<T> toCompletable(ListenableFuture<T> lf) {
        CompletableFuture<T> cf = new CompletableFuture<>();
        Futures.addCallback(lf, new FutureCallback<>() {
            @Override
            public void onSuccess(T result) {
                cf.complete(result);
            }

            @Override
            public void onFailure(Throwable t) {
                cf.completeExceptionally(t);
            }
        }, MoreExecutors.directExecutor());
        return cf;
    }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}
