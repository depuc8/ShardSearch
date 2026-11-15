package io.shardsearch.broker;

import io.shardsearch.proto.TermStatsRequest;
import io.shardsearch.proto.TermStatsResponse;
import io.shardsearch.search.CollectionStats;
import io.shardsearch.search.FixedStatistics;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Global IDF. Each shard only knows its own document frequencies, so the same document would
 * score differently depending on which shard holds it. The broker asks every shard for its
 * counts, sums them, and sends the sums with the query so every shard scores as one big index
 * would.
 *
 * <p>The index is immutable while serving, so a term's global document frequency never changes:
 * it is fetched once and cached. A warm cache costs no extra round trip per query. Sums are only
 * cached when every shard answered; with a shard down the query proceeds on the partial sums.
 */
public final class GlobalStatsCache {

    private final List<ReplicaSet> shards;
    private final long timeoutMillis;
    private final ConcurrentHashMap<String, Long> docFreqs = new ConcurrentHashMap<>();
    private volatile CollectionStats collection;

    public GlobalStatsCache(List<ReplicaSet> shards, long timeoutMillis) {
        this.shards = shards;
        this.timeoutMillis = timeoutMillis;
    }

    public int cachedTerms() {
        return docFreqs.size();
    }

    /** Global statistics for {@code terms}, fetching only what is not cached yet. */
    public FixedStatistics statsFor(List<String> terms) {
        List<String> missing = new ArrayList<>();
        for (String t : terms) {
            if (!docFreqs.containsKey(t)) {
                missing.add(t);
            }
        }
        CollectionStats coll = collection;
        Map<String, Long> result = new HashMap<>();
        if (!missing.isEmpty() || coll == null) {
            TermStatsRequest req = TermStatsRequest.newBuilder().addAllTerms(missing).build();
            List<CompletableFuture<TermStatsResponse>> futures = new ArrayList<>();
            for (ReplicaSet rs : shards) {
                futures.add(rs.termStats(req, timeoutMillis));
            }
            long docs = 0;
            long tokens = 0;
            boolean complete = true;
            Map<String, Long> sums = new HashMap<>();
            for (CompletableFuture<TermStatsResponse> f : futures) {
                try {
                    TermStatsResponse r = f.join();
                    docs += r.getDocCount();
                    tokens += r.getTotalTokens();
                    r.getDocFreqsMap().forEach((t, df) -> sums.merge(t, df, Long::sum));
                } catch (RuntimeException e) {
                    complete = false;
                }
            }
            for (String t : missing) {
                sums.putIfAbsent(t, 0L);
            }
            if (complete) {
                docFreqs.putAll(sums);
                if (collection == null) {
                    collection = new CollectionStats(docs, tokens);
                }
                coll = collection;
            } else {
                result.putAll(sums);
                if (coll == null) {
                    coll = new CollectionStats(docs, tokens);
                }
            }
        }
        for (String t : terms) {
            Long df = docFreqs.get(t);
            if (df != null) {
                result.put(t, df);
            }
        }
        return new FixedStatistics(coll, Map.copyOf(result));
    }
}
