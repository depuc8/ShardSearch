package io.shardsearch.broker;

import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.staticfiles.Location;
import io.shardsearch.search.Operator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST API and the search page.
 *
 * <pre>
 *   GET /api/search?q=...&amp;k=10&amp;op=or|and&amp;snippets=true&amp;cache=true&amp;exhaustive=false
 *   GET /api/suggest?q=sol   title autocomplete
 *   GET /api/health     cluster view: every shard, every replica, healthy or not
 *   GET /api/metrics    latency percentiles and counters
 *   GET /               the one-page search UI
 * </pre>
 */
public final class BrokerServer implements AutoCloseable {

    private final Broker broker;
    private final Javalin app;

    public BrokerServer(Broker broker, int port) {
        this.broker = broker;
        this.app = Javalin.create(cfg -> {
            cfg.staticFiles.add(sf -> {
                sf.hostedPath = "/";
                sf.directory = "/public";
                sf.location = Location.CLASSPATH;
            });
            cfg.showJavalinBanner = false;
            cfg.useVirtualThreads = true;
        });
        app.get("/api/search", this::search);
        app.get("/api/health", this::health);
        app.get("/api/suggest", ctx -> {
            String q = ctx.queryParam("q");
            ctx.json(q == null || q.isBlank() ? List.of() : broker.suggest(q, parseInt(ctx.queryParam("k"), 8)));
        });
        app.get("/api/metrics", ctx -> ctx.json(broker.metrics().summary()));
        app.exception(IllegalArgumentException.class, (e, ctx) -> ctx.status(400).json(Map.of("error", e.getMessage())));
        app.start(port);
    }

    public int port() {
        return app.port();
    }

    private void search(Context ctx) {
        String q = ctx.queryParam("q");
        if (q == null || q.isBlank()) {
            throw new IllegalArgumentException("missing q");
        }
        int k = parseInt(ctx.queryParam("k"), 10);
        SearchRequest req = new SearchRequest(q, k, Operator.parse(ctx.queryParam("op")),
                parseBool(ctx.queryParam("snippets"), true),
                parseBool(ctx.queryParam("exhaustive"), false),
                parseBool(ctx.queryParam("cache"), true));
        ctx.json(broker.search(req));
    }

    private void health(Context ctx) {
        List<Map<String, Object>> shards = new ArrayList<>();
        boolean allUp = true;
        for (ReplicaSet rs : broker.shards()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("shard", rs.shardId());
            List<Map<String, Object>> reps = new ArrayList<>();
            boolean anyUp = false;
            for (ReplicaSet.ReplicaState r : rs.states()) {
                reps.add(Map.of("replica", r.id(), "healthy", r.healthy(), "failures", r.consecutiveFailures()));
                anyUp |= r.healthy();
            }
            m.put("replicas", reps);
            m.put("available", anyUp);
            allUp &= anyUp;
            shards.add(m);
        }
        ctx.json(Map.of("status", allUp ? "ok" : "degraded", "shards", shards,
                "cachedTerms", broker.globalStats().cachedTerms(), "resultCacheEntries", broker.cache().size()));
    }

    private static int parseInt(String s, int dflt) {
        try {
            return s == null ? dflt : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a number: " + s);
        }
    }

    private static boolean parseBool(String s, boolean dflt) {
        return s == null ? dflt : Boolean.parseBoolean(s);
    }

    @Override
    public void close() {
        app.stop();
    }
}
