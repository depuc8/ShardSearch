package io.shardsearch.shard;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.shardsearch.proto.FetchRequest;
import io.shardsearch.proto.FetchResponse;
import io.shardsearch.proto.HealthRequest;
import io.shardsearch.proto.HealthResponse;
import io.shardsearch.proto.ShardSearchRequest;
import io.shardsearch.proto.ShardSearchResponse;
import io.shardsearch.proto.ShardServiceGrpc;
import io.shardsearch.proto.TermStatsRequest;
import io.shardsearch.proto.TermStatsResponse;
import java.util.concurrent.atomic.AtomicLong;

/** gRPC adapter over {@link ShardSearchService}, with fault injection on the search path. */
public final class ShardGrpcService extends ShardServiceGrpc.ShardServiceImplBase {

    private final ShardSearchService service;
    private final FaultInjector faults;
    private final AtomicLong searches = new AtomicLong();

    public ShardGrpcService(ShardSearchService service, FaultInjector faults) {
        this.service = service;
        this.faults = faults;
    }

    public long searches() {
        return searches.get();
    }

    @Override
    public void search(ShardSearchRequest request, StreamObserver<ShardSearchResponse> obs) {
        try {
            faults.apply();
            searches.incrementAndGet();
            obs.onNext(service.search(request));
            obs.onCompleted();
        } catch (RuntimeException e) {
            obs.onError(Status.INTERNAL.withDescription(e.getMessage()).withCause(e).asRuntimeException());
        }
    }

    @Override
    public void termStats(TermStatsRequest request, StreamObserver<TermStatsResponse> obs) {
        try {
            obs.onNext(service.termStats(request));
            obs.onCompleted();
        } catch (RuntimeException e) {
            obs.onError(Status.INTERNAL.withDescription(e.getMessage()).asRuntimeException());
        }
    }

    @Override
    public void fetch(FetchRequest request, StreamObserver<FetchResponse> obs) {
        try {
            obs.onNext(service.fetch(request));
            obs.onCompleted();
        } catch (RuntimeException e) {
            obs.onError(Status.INTERNAL.withDescription(e.getMessage()).asRuntimeException());
        }
    }

    @Override
    public void suggest(io.shardsearch.proto.SuggestRequest request, StreamObserver<io.shardsearch.proto.SuggestResponse> obs) {
        try {
            obs.onNext(service.suggest(request));
            obs.onCompleted();
        } catch (RuntimeException e) {
            obs.onError(Status.INTERNAL.withDescription(e.getMessage()).asRuntimeException());
        }
    }

    @Override
    public void health(HealthRequest request, StreamObserver<HealthResponse> obs) {
        obs.onNext(service.health());
        obs.onCompleted();
    }
}
