package io.shardsearch.broker;

import io.shardsearch.analysis.Analyzer;
import io.shardsearch.analysis.EnglishAnalyzer;
import io.shardsearch.proto.DocRef;
import io.shardsearch.proto.FetchRequest;
import io.shardsearch.proto.FetchResponse;
import io.shardsearch.proto.FetchedDoc;
import io.shardsearch.proto.Hit;
import io.shardsearch.proto.ShardSearchRequest;
import io.shardsearch.proto.ShardSearchResponse;
import io.shardsearch.search.FixedStatistics;
import io.shardsearch.search.Query;
import io.shardsearch.search.QueryParser;
import io.shardsearch.search.ScoredDoc;
import io.shardsearch.shard.ProtoConvert;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Scatter-gather over document-partitioned shards.
 *
 * <ol>
 *   <li>Parse and analyse the query once, with the same analyzer the indexer used.</li>
 *   <li>Attach global term statistics (cached) so every shard scores like a single index.</li>
 *   <li>Send the query to one replica of every shard in parallel.</li>
 *   <li>Wait until all answer or the query deadline passes, whichever is first.</li>
 *   <li>Merge the per-shard top k into the global top k: score descending, then global id
 *       ascending, the same total order every shard uses, so results are deterministic.</li>
 * </ol>
 *
 * The merge is O(S·k log(S·k)) for S shards: tiny next to the shard work.
 */
public final class Broker implements AutoCloseable {

    /** Tuning knobs. */
    public record Config(long queryTimeoutMillis, boolean globalIdf, int cacheEntries, String docUrlPrefix,
                         boolean queryThenFetch, boolean titleBoost) {
        public static Config defaults() {
            return new Config(1000, true, 10_000, "https://simple.wikipedia.org/?curid=", true, true);
        }

        /** Rank documents whose title contains the query words higher. */
        public Config withTitleBoost(boolean t) {
            return new Config(queryTimeoutMillis, globalIdf, cacheEntries, docUrlPrefix, queryThenFetch, t);
        }

        public Config withTimeout(long ms) {
            return new Config(ms, globalIdf, cacheEntries, docUrlPrefix, queryThenFetch, titleBoost);
        }

        public Config withGlobalIdf(boolean g) {
            return new Config(queryTimeoutMillis, g, cacheEntries, docUrlPrefix, queryThenFetch, titleBoost);
        }

        public Config withCacheEntries(int n) {
            return new Config(queryTimeoutMillis, globalIdf, n, docUrlPrefix, queryThenFetch, titleBoost);
        }

        public Config withDocUrlPrefix(String p) {
            return new Config(queryTimeoutMillis, globalIdf, cacheEntries, p, queryThenFetch, titleBoost);
        }

        /** false = single phase: every shard returns titles and snippets for its own top k. */
        public Config withQueryThenFetch(boolean q) {
            return new Config(queryTimeoutMillis, globalIdf, cacheEntries, docUrlPrefix, q, titleBoost);
        }
    }

    private final List<ReplicaSet> shards;
    private final Config config;
    private final QueryParser parser;
    private final GlobalStatsCache stats;
    private final ResultCache cache;
    private final BrokerMetrics metrics = new BrokerMetrics();
    private final AtomicLong requestIds = new AtomicLong();
    private HealthChecker healthChecker;

    public Broker(List<ReplicaSet> shards, Config config) {
        this(shards, config, new EnglishAnalyzer());
    }

    public Broker(List<ReplicaSet> shards, Config config, Analyzer analyzer) {
        List<ReplicaSet> sorted = new ArrayList<>(shards);
        sorted.sort(Comparator.comparingInt(ReplicaSet::shardId));
        this.shards = List.copyOf(sorted);
        this.config = config;
        this.parser = new QueryParser(analyzer);
        this.stats = new GlobalStatsCache(this.shards, config.queryTimeoutMillis());
        this.cache = new ResultCache(config.cacheEntries());
    }

    /** Starts background health checks of every replica. */
    public Broker startHealthChecks(long intervalMillis) {
        if (healthChecker == null) {
            healthChecker = new HealthChecker(shards, intervalMillis, Math.max(50, intervalMillis / 2));
        }
        return this;
    }

    public List<ReplicaSet> shards() {
        return shards;
    }

    public BrokerMetrics metrics() {
        return metrics;
    }

    public ResultCache cache() {
        return cache;
    }

    public GlobalStatsCache globalStats() {
        return stats;
    }

    public SearchResponse search(SearchRequest req) {
        long t0 = System.nanoTime();
        try {
            SearchResponse r = doSearch(req, t0);
            metrics.record(System.nanoTime() - t0, r.partial(), r.cached());
            return r;
        } catch (RuntimeException e) {
            metrics.recordError();
            throw e;
        }
    }

    private SearchResponse doSearch(SearchRequest req, long t0) {
        long deadline = t0 + TimeUnit.MILLISECONDS.toNanos(config.queryTimeoutMillis());
        Query q = parser.parse(req.query(), req.operator(), config.titleBoost());
        int k = Math.max(1, Math.min(req.k(), 1000));
        if (q.isEmpty()) {
            return new SearchResponse(req.query(), List.of(), q.operator().name(), List.of(), 0, false, List.of(), false,
                    0, List.of());
        }
        String cacheKey = q.canonical() + "|k=" + k + "|s=" + req.snippets() + "|x=" + req.exhaustive()
                + "|g=" + config.globalIdf();
        if (req.useCache()) {
            SearchResponse hit = cache.get(cacheKey);
            if (hit != null) {
                return new SearchResponse(hit.query(), hit.terms(), hit.operator(), hit.results(), hit.matched(),
                        false, List.of(), true, millisSince(t0), hit.shards());
            }
        }

        ShardSearchRequest.Builder rb = ShardSearchRequest.newBuilder()
                .setQuery(ProtoConvert.toProto(q))
                .setK(k)
                .setExhaustive(req.exhaustive())
                .setWithSnippets(req.snippets() && !config.queryThenFetch())
                .setIdsOnly(config.queryThenFetch())
                .setRequestId(Long.toString(requestIds.incrementAndGet()));
        if (config.globalIdf()) {
            FixedStatistics fs = stats.statsFor(q.terms());
            rb.setStats(ProtoConvert.toProto(fs));
        }
        ShardSearchRequest shardReq = rb.build();

        // scatter
        int s = shards.size();
        List<CompletableFuture<ShardSearchResponse>> futures = new ArrayList<>(s);
        long[] sentAt = new long[s];
        for (int i = 0; i < s; i++) {
            long remaining = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            sentAt[i] = System.nanoTime();
            futures.add(shards.get(i).search(shardReq, remaining));
        }
        // gather, bounded by the query deadline
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException | java.util.concurrent.ExecutionException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // fall through: use whatever finished
        }

        List<Candidate> all = new ArrayList<>();
        List<Integer> failed = new ArrayList<>();
        List<SearchResponse.ShardStatus> statuses = new ArrayList<>();
        long matched = 0;
        for (int i = 0; i < s; i++) {
            CompletableFuture<ShardSearchResponse> f = futures.get(i);
            int shardId = shards.get(i).shardId();
            if (f.isDone() && !f.isCompletedExceptionally()) {
                ShardSearchResponse r = f.join();
                matched += r.getMatched();
                for (Hit h : r.getHitsList()) {
                    all.add(new Candidate(h, shardId));
                }
                statuses.add(new SearchResponse.ShardStatus(shardId, r.getReplicaId(), true, r.getTookMicros() / 1000.0, null));
            } else {
                failed.add(shardId);
                String err = f.isDone() ? rootMessage(f) : "timeout after " + config.queryTimeoutMillis() + " ms";
                f.cancel(true);
                statuses.add(new SearchResponse.ShardStatus(shardId, null, false, millisSince(sentAt[i]), err));
            }
        }
        // merge per-shard top k into global top k with the shared total order
        all.sort((a, b) -> ScoredDoc.BEST_FIRST.compare(a.asScored(), b.asScored()));
        List<Candidate> top = all.subList(0, Math.min(k, all.size()));
        java.util.Map<Long, FetchedDoc> fetched = config.queryThenFetch()
                ? fetch(top, q, req.snippets(), deadline, failed) : java.util.Map.of();
        List<SearchResponse.Result> results = new ArrayList<>(top.size());
        for (Candidate c : top) {
            FetchedDoc f = fetched.get(c.hit.getGlobalId());
            String title = f != null ? f.getTitle() : c.hit.getTitle();
            String snippet = f != null ? f.getSnippet() : c.hit.getSnippet();
            results.add(new SearchResponse.Result(c.hit.getGlobalId(), title, c.hit.getScore(),
                    snippet, c.shard, config.docUrlPrefix() + c.hit.getGlobalId()));
        }
        boolean partial = !failed.isEmpty();
        List<String> shownTerms = q.terms().stream().filter(t -> !io.shardsearch.index.MemoryIndex.isTitleTerm(t)).toList();
        SearchResponse resp = new SearchResponse(req.query(), shownTerms, q.operator().name(), results, matched, partial,
                failed, false, millisSince(t0), statuses);
        if (req.useCache() && !partial) {
            cache.put(cacheKey, resp);
        }
        return resp;
    }

    /**
     * Phase 2 of query-then-fetch: only the documents in the global top k need titles and
     * snippets, so each shard that owns some of them gets one Fetch call (in parallel, with
     * failover). Snippets cost a full re-analysis of an article, so this cuts that work from
     * S x k documents to k. A shard whose fetch fails is reported as failed (partial results).
     */
    private java.util.Map<Long, FetchedDoc> fetch(List<Candidate> top, Query q, boolean snippets, long deadline,
                                                  List<Integer> failed) {
        java.util.Map<Integer, FetchRequest.Builder> byShard = new java.util.TreeMap<>();
        for (Candidate c : top) {
            byShard.computeIfAbsent(c.shard, x -> FetchRequest.newBuilder().addAllTerms(q.terms()).setWithSnippets(snippets))
                    .addDocs(DocRef.newBuilder().setGlobalId(c.hit.getGlobalId())
                            .setSegment(c.hit.getSegment()).setDoc(c.hit.getDoc()));
        }
        // the fetch gets the remaining query time, but never less than a small floor
        long remaining = Math.max(50, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        java.util.Map<Integer, CompletableFuture<FetchResponse>> futures = new java.util.TreeMap<>();
        for (var e : byShard.entrySet()) {
            futures.put(e.getKey(), shardById(e.getKey()).fetch(e.getValue().build(), remaining));
        }
        java.util.Map<Long, FetchedDoc> out = new java.util.HashMap<>();
        for (var e : futures.entrySet()) {
            try {
                for (FetchedDoc d : e.getValue().get(remaining, TimeUnit.MILLISECONDS).getDocsList()) {
                    out.put(d.getGlobalId(), d);
                }
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                if (!failed.contains(e.getKey())) {
                    failed.add(e.getKey());
                }
            }
        }
        return out;
    }

    private ReplicaSet shardById(int id) {
        for (ReplicaSet rs : shards) {
            if (rs.shardId() == id) {
                return rs;
            }
        }
        throw new IllegalStateException("no shard " + id);
    }

    /** One autocomplete entry. */
    public record Suggestion(long id, String title, double weight) {
    }

    /** Title autocomplete: asks every shard, keeps the k heaviest. Shards that miss the deadline are skipped. */
    public List<Suggestion> suggest(String prefix, int k) {
        io.shardsearch.proto.SuggestRequest req = io.shardsearch.proto.SuggestRequest.newBuilder().setPrefix(prefix).setK(k).build();
        long timeout = Math.min(config.queryTimeoutMillis(), 300);
        List<CompletableFuture<io.shardsearch.proto.SuggestResponse>> fs = new ArrayList<>();
        for (ReplicaSet rs : shards) {
            fs.add(rs.suggest(req, timeout));
        }
        List<Suggestion> all = new ArrayList<>();
        for (var f : fs) {
            try {
                for (var s : f.get(timeout + 50, TimeUnit.MILLISECONDS).getSuggestionsList()) {
                    all.add(new Suggestion(s.getGlobalId(), s.getTitle(), s.getWeight()));
                }
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        all.sort((a, b) -> a.weight() != b.weight() ? Double.compare(b.weight(), a.weight()) : Long.compare(a.id(), b.id()));
        return all.subList(0, Math.min(k, all.size()));
    }

    private record Candidate(Hit hit, int shard) {
        ScoredDoc asScored() {
            return new ScoredDoc(hit.getGlobalId(), hit.getScore(), shard, 0);
        }
    }

    private static String rootMessage(CompletableFuture<?> f) {
        try {
            f.join();
            return null;
        } catch (RuntimeException e) {
            Throwable t = e;
            while (t.getCause() != null) {
                t = t.getCause();
            }
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private static double millisSince(long t0) {
        return (System.nanoTime() - t0) / 1e6;
    }

    @Override
    public void close() {
        if (healthChecker != null) {
            healthChecker.close();
        }
        shards.forEach(ReplicaSet::close);
    }
}
