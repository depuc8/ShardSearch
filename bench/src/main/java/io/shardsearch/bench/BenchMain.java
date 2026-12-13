package io.shardsearch.bench;

import io.shardsearch.analysis.EnglishAnalyzer;
import io.shardsearch.broker.Broker;
import io.shardsearch.broker.GrpcShardClient;
import io.shardsearch.broker.LocalShardClient;
import io.shardsearch.broker.ReplicaSet;
import io.shardsearch.broker.SearchRequest;
import io.shardsearch.broker.SearchResponse;
import io.shardsearch.broker.ShardClient;
import io.shardsearch.index.Index;
import io.shardsearch.ingest.Indexer;
import io.shardsearch.search.Bm25Scorer;
import io.shardsearch.search.IndexSearcher;
import io.shardsearch.search.Operator;
import io.shardsearch.search.Query;
import io.shardsearch.search.QueryParser;
import io.shardsearch.search.ScoredDoc;
import io.shardsearch.search.TopDocs;
import io.shardsearch.shard.FaultInjector;
import io.shardsearch.shard.ShardSearchService;
import io.shardsearch.shard.ShardServer;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Benchmark driver. Every experiment writes a CSV and a text summary into {@code --out}
 * (default {@code bench-results/}).
 *
 * <pre>
 *   querylog    --index idx/shard-0 --out-file q.tsv [--n 2000]
 *   indexing    --dump D --threads 1,2,4,8 [--limit N]
 *   query-types --index idx-1 --queries q.tsv
 *   shards      --indexes idx-1,idx-2,idx-4,idx-8 --queries q.tsv [--seconds 10] [--clients 8]
 *   failure     --index idx-2 --queries q.tsv [--seconds 20] [--clients 8] [--hedge-ms 0]
 *   lucene      --dump D --lucene-index L --index idx-1 --queries q.tsv
 *   idf         --index idx-4 --queries q.tsv
 *   http-load   --url http://broker:8080 --queries q.tsv [--clients 1,8,32] [--seconds 60] [--warmup 15]
 *               [--cache false] [--name label]      closed-loop load against a running cluster
 * </pre>
 */
public final class BenchMain {

    private final Map<String, String> opts;
    private final Path out;

    private BenchMain(Map<String, String> opts) throws IOException {
        this.opts = opts;
        this.out = Path.of(opts.getOrDefault("out", "bench-results"));
        Files.createDirectories(out);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("commands: querylog indexing query-types shards failure lucene idf");
            System.exit(2);
        }
        Map<String, String> o = new LinkedHashMap<>();
        for (int i = 1; i + 1 < args.length; i += 2) {
            o.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        BenchMain b = new BenchMain(o);
        switch (args[0]) {
            case "querylog" -> b.querylog();
            case "indexing" -> b.indexing();
            case "query-types" -> b.queryTypes();
            case "shards" -> b.shards();
            case "failure" -> b.failure();
            case "lucene" -> b.lucene();
            case "idf" -> b.idf();
            case "http-load" -> b.httpLoad();
            default -> throw new IllegalArgumentException("unknown command " + args[0]);
        }
        System.exit(0);
    }

    private String req(String k) {
        String v = opts.get(k);
        if (v == null) {
            throw new IllegalArgumentException("missing --" + k);
        }
        return v;
    }

    private static String setup() {
        Runtime rt = Runtime.getRuntime();
        return String.format("setup: %s %s, %d cpus, max heap %d MB, JVM %s, os %s %s%n",
                System.getProperty("java.vm.name"), System.getProperty("java.version"), rt.availableProcessors(),
                rt.maxMemory() >> 20, ManagementFactory.getRuntimeMXBean().getVmVersion(),
                System.getProperty("os.name"), System.getProperty("os.version"));
    }

    private void writeResult(String name, String csv, String summary) throws IOException {
        Files.writeString(out.resolve(name + ".csv"), csv);
        Files.writeString(out.resolve(name + ".txt"), setup() + summary);
        System.out.println(summary);
    }

    // ------------------------------------------------------------------------------------ querylog

    void querylog() throws IOException {
        List<QueryLog.Entry> log = QueryLog.build(Path.of(req("index")), Integer.parseInt(opts.getOrDefault("n", "2000")), 42);
        QueryLog.write(log, Path.of(req("out-file")));
        Map<String, Integer> counts = new TreeMap<>();
        log.forEach(e -> counts.merge(e.category(), 1, Integer::sum));
        System.out.println("wrote " + log.size() + " queries " + counts);
    }

    // ------------------------------------------------------------------------------------ indexing

    void indexing() throws Exception {
        Path dump = Path.of(req("dump"));
        long limit = Long.parseLong(opts.getOrDefault("limit", Long.toString(Long.MAX_VALUE)));
        StringBuilder csv = new StringBuilder("threads,docs,seconds,docs_per_s,flush_ms,merge_ms,merges,index_bytes\n");
        StringBuilder sum = new StringBuilder("Indexing speed vs threads (1 shard, 1 GB RAM buffer, force-merge to 1 segment)\n");
        for (String t : req("threads").split(",")) {
            int threads = Integer.parseInt(t.trim());
            Path tmp = Files.createTempDirectory(out.toAbsolutePath(), "idx-");
            Indexer.Report r = Indexer.run(dump, tmp, 1, threads, 1024, limit, 1);
            deleteTree(tmp);
            csv.append(String.format("%d,%d,%.2f,%.0f,%d,%d,%d,%d%n", threads, r.docs(), r.seconds(), r.docsPerSecond(),
                    r.flushMillis(), r.mergeMillis(), r.merges(), r.indexBytes()));
            sum.append(String.format("threads=%2d  %7.1f s  %,8.0f docs/s  flush %,d ms  merge %,d ms (%d merges)%n", threads,
                    r.seconds(), r.docsPerSecond(), r.flushMillis(), r.mergeMillis(), r.merges()));
            System.err.print(sum);
        }
        writeResult("indexing", csv.toString(), sum.toString());
    }

    // ------------------------------------------------------------------------------------ query types + WAND

    void queryTypes() throws Exception {
        List<QueryLog.Entry> log = QueryLog.read(Path.of(req("queries")));
        try (Index idx = Index.open(Path.of(req("index")).resolve("shard-0"))) {
            IndexSearcher searcher = new IndexSearcher(idx.segments(), new Bm25Scorer());
            QueryParser parser = new QueryParser(new EnglishAnalyzer());
            // warm-up: page in postings and JIT the hot loops
            for (int rep = 0; rep < 2; rep++) {
                for (QueryLog.Entry e : log) {
                    for (Operator op : Operator.values()) {
                        searcher.search(parser.parse(e.query(), op), 10, searcher.localStatistics(), IndexSearcher.Mode.WAND);
                        searcher.search(parser.parse(e.query(), op), 10, searcher.localStatistics(), IndexSearcher.Mode.EXHAUSTIVE);
                    }
                }
            }
            StringBuilder csv = new StringBuilder("category,op,mode," + Latency.csvHeader() + ",avg_docs_scored\n");
            StringBuilder sum = new StringBuilder("Query cost by type, single node, single thread, top 10, "
                    + idx.docCount() + " docs\n");
            Map<String, List<QueryLog.Entry>> byCat = new TreeMap<>();
            log.forEach(e -> byCat.computeIfAbsent(e.category(), k -> new ArrayList<>()).add(e));
            byCat.put("ALL", log);
            for (var cat : byCat.entrySet()) {
                for (Operator op : Operator.values()) {
                    for (IndexSearcher.Mode mode : IndexSearcher.Mode.values()) {
                        if (op == Operator.AND && mode == IndexSearcher.Mode.WAND) {
                            continue; // WAND applies to OR; AND is already a conjunction
                        }
                        Latency lat = new Latency();
                        long scored = 0;
                        for (QueryLog.Entry e : cat.getValue()) {
                            Query q = parser.parse(e.query(), op);
                            long t0 = System.nanoTime();
                            TopDocs td = searcher.search(q, 10, searcher.localStatistics(), mode);
                            lat.record(System.nanoTime() - t0);
                            scored += td.matched();
                        }
                        double avgScored = (double) scored / cat.getValue().size();
                        csv.append(cat.getKey()).append(',').append(op).append(',').append(mode).append(',')
                                .append(lat.csv()).append(',').append(String.format("%.1f", avgScored)).append('\n');
                        sum.append(String.format("%-8s %-3s %-10s %s  docs scored avg %,.0f%n", cat.getKey(), op, mode,
                                lat.summary(), avgScored));
                    }
                }
            }
            writeResult("query-types", csv.toString(), sum.toString());
        }
    }

    // ------------------------------------------------------------------------------------ shard count

    /** In-JVM cluster: S shard servers (gRPC on localhost), 1 or more replicas each. */
    static final class Cluster implements AutoCloseable {
        final List<List<ShardServer>> servers = new ArrayList<>();
        final Broker broker;

        Cluster(Path root, int replicas, ReplicaSet.Config rcfg, Broker.Config bcfg) throws IOException {
            List<Path> shardDirs;
            try (Stream<Path> s = Files.list(root)) {
                shardDirs = s.filter(p -> p.getFileName().toString().startsWith("shard-")).sorted().toList();
            }
            List<ReplicaSet> sets = new ArrayList<>();
            for (int s = 0; s < shardDirs.size(); s++) {
                List<ShardServer> reps = new ArrayList<>();
                List<ShardClient> clients = new ArrayList<>();
                for (int r = 0; r < replicas; r++) {
                    Index idx = Index.open(root.resolve("shard-" + s), false);
                    ShardServer srv = new ShardServer(new ShardSearchService(idx, "s" + s + "r" + r), 0, new FaultInjector(),
                            Runtime.getRuntime().availableProcessors());
                    reps.add(srv);
                    clients.add(new GrpcShardClient("localhost:" + srv.port()));
                }
                servers.add(reps);
                sets.add(new ReplicaSet(s, clients, rcfg));
            }
            broker = new Broker(sets, bcfg).startHealthChecks(250);
        }

        @Override
        public void close() {
            broker.close();
            servers.forEach(l -> l.forEach(ShardServer::close));
        }
    }

    static SearchRequest request(QueryLog.Entry e) {
        return SearchRequest.of(e.query()).withCache(false);
    }

    /** Closed-loop load: {@code clients} threads replay the log for {@code seconds}. */
    static Latency closedLoop(Broker broker, List<QueryLog.Entry> log, int clients, double seconds) throws Exception {
        Latency lat = new Latency();
        AtomicInteger next = new AtomicInteger();
        ConcurrentLinkedQueue<Long> samples = new ConcurrentLinkedQueue<>();
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService ex = Executors.newFixedThreadPool(clients);
        long t0 = System.nanoTime();
        List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
        for (int c = 0; c < clients; c++) {
            fs.add(ex.submit(() -> {
                while (!stop.get()) {
                    QueryLog.Entry e = log.get(Math.floorMod(next.getAndIncrement(), log.size()));
                    long s = System.nanoTime();
                    broker.search(request(e));
                    samples.add(System.nanoTime() - s);
                }
            }));
        }
        Thread.sleep((long) (seconds * 1000));
        stop.set(true);
        for (var f : fs) {
            f.get();
        }
        ex.shutdown();
        lat.wallSeconds = (System.nanoTime() - t0) / 1e9;
        samples.forEach(lat::record);
        return lat;
    }

    void shards() throws Exception {
        List<QueryLog.Entry> log = QueryLog.read(Path.of(req("queries")));
        double seconds = Double.parseDouble(opts.getOrDefault("seconds", "10"));
        int clients = Integer.parseInt(opts.getOrDefault("clients", "8"));
        StringBuilder csv = new StringBuilder("shards,mode," + Latency.csvHeader() + ",avg_shard_ms,avg_slowest_shard_ms\n");
        StringBuilder sum = new StringBuilder("Shard count: same corpus split into S document-partitioned shards, "
                + "in-JVM gRPC shard servers on one machine, broker with global IDF, snippets on, cache off\n");
        for (String root : req("indexes").split(",")) {
            try (Cluster c = new Cluster(Path.of(root.trim()), 1, ReplicaSet.Config.defaults(),
                    Broker.Config.defaults().withCacheEntries(0).withTimeout(5000))) {
                int s = c.broker.shards().size();
                for (QueryLog.Entry e : log) { // warm-up
                    c.broker.search(request(e));
                }
                Latency single = new Latency();
                double shardSum = 0;
                double slowestSum = 0;
                long t0 = System.nanoTime();
                for (QueryLog.Entry e : log) {
                    long q0 = System.nanoTime();
                    SearchResponse r = c.broker.search(request(e));
                    single.record(System.nanoTime() - q0);
                    double slowest = 0;
                    for (SearchResponse.ShardStatus st : r.shards()) {
                        shardSum += st.tookMillis() / Math.max(1, r.shards().size());
                        slowest = Math.max(slowest, st.tookMillis());
                    }
                    slowestSum += slowest;
                }
                single.wallSeconds = (System.nanoTime() - t0) / 1e9;
                double avgShard = shardSum / log.size();
                double avgSlowest = slowestSum / log.size();
                csv.append(String.format("%d,1-client,%s,%.3f,%.3f%n", s, single.csv(), avgShard, avgSlowest));
                sum.append(String.format("S=%d 1 client : %s  avg shard work %.2f ms, avg slowest shard %.2f ms%n",
                        s, single.summary(), avgShard, avgSlowest));
                Latency load = closedLoop(c.broker, log, clients, seconds);
                csv.append(String.format("%d,%d-clients,%s,,%n", s, clients, load.csv()));
                sum.append(String.format("S=%d %d clients: %s%n", s, clients, load.summary()));
                System.err.print(sum);
            }
        }
        writeResult("shards", csv.toString(), sum.toString());
    }

    // ------------------------------------------------------------------------------------ failure

    void failure() throws Exception {
        List<QueryLog.Entry> log = QueryLog.read(Path.of(req("queries")));
        double seconds = Double.parseDouble(opts.getOrDefault("seconds", "20"));
        int clients = Integer.parseInt(opts.getOrDefault("clients", "8"));
        long hedge = Long.parseLong(opts.getOrDefault("hedge-ms", "0"));
        long windowMs = 250;
        try (Cluster c = new Cluster(Path.of(req("index")), 2, ReplicaSet.Config.defaults().withHedgeAfter(hedge),
                Broker.Config.defaults().withCacheEntries(0))) {
            for (QueryLog.Entry e : log) {
                c.broker.search(request(e));
            }
            int windows = (int) (seconds * 1000 / windowMs);
            Latency[] perWindow = new Latency[windows];
            long[] failed = new long[windows];
            long[] partial = new long[windows];
            for (int i = 0; i < windows; i++) {
                perWindow[i] = new Latency();
            }
            AtomicBoolean stop = new AtomicBoolean();
            AtomicInteger next = new AtomicInteger();
            long t0 = System.nanoTime();
            ExecutorService ex = Executors.newFixedThreadPool(clients);
            List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
            for (int k = 0; k < clients; k++) {
                fs.add(ex.submit(() -> {
                    while (!stop.get()) {
                        QueryLog.Entry e = log.get(Math.floorMod(next.getAndIncrement(), log.size()));
                        long s = System.nanoTime();
                        boolean fail = false;
                        boolean part = false;
                        try {
                            part = c.broker.search(request(e)).partial();
                        } catch (RuntimeException err) {
                            fail = true;
                        }
                        long end = System.nanoTime();
                        int w = (int) (TimeUnit.NANOSECONDS.toMillis(end - t0) / windowMs);
                        if (w < windows) {
                            synchronized (perWindow[w]) {
                                perWindow[w].record(end - s);
                                if (fail) {
                                    failed[w]++;
                                }
                                if (part) {
                                    partial[w]++;
                                }
                            }
                        }
                    }
                }));
            }
            long killAt = (long) (seconds * 1000 / 2);
            Thread.sleep(killAt);
            ShardServer victim = c.servers.get(0).get(0);
            victim.kill();
            System.err.printf("killed shard 0 replica 0 at t=%d ms%n", killAt);
            Thread.sleep((long) (seconds * 1000) - killAt);
            stop.set(true);
            for (var f : fs) {
                f.get();
            }
            ex.shutdown();
            StringBuilder csv = new StringBuilder("t_ms,queries,failed,partial,p50_ms,p99_ms,max_ms\n");
            long totalQ = 0;
            long totalF = 0;
            long totalP = 0;
            double p99Before = 0;
            double p99After = 0;
            double maxSpike = 0;
            int before = 0;
            int after = 0;
            for (int w = 0; w < windows; w++) {
                Latency l = perWindow[w];
                csv.append(String.format("%d,%d,%d,%d,%.3f,%.3f,%.3f%n", w * windowMs, l.count, failed[w], partial[w],
                        l.p(50), l.p(99), l.h.getMaxValue() / 1000.0));
                totalQ += l.count;
                totalF += failed[w];
                totalP += partial[w];
                long tw = w * windowMs;
                if (tw >= 1000 && tw < killAt - windowMs) {
                    p99Before += l.p(99);
                    before++;
                } else if (tw >= killAt + 2000) {
                    p99After += l.p(99);
                    after++;
                }
                if (tw >= killAt - windowMs && tw < killAt + 2000) {
                    maxSpike = Math.max(maxSpike, l.p(99));
                }
            }
            String sum = String.format("""
                    Failure drill: 2 shards x 2 replicas (in-JVM gRPC), %d closed-loop clients, %.0f s, \
                    shard 0 replica 0 killed at t=%d ms, hedge=%d ms
                    queries=%d failed=%d partial=%d
                    p99 per %d ms window: before kill avg %.2f ms, worst window around the kill %.2f ms, \
                    after (1 replica left) avg %.2f ms
                    """, clients, seconds, killAt, hedge, totalQ, totalF, totalP, windowMs, p99Before / Math.max(1, before),
                    maxSpike, p99After / Math.max(1, after));
            writeResult("failure" + (hedge > 0 ? "-hedged" : ""), csv.toString(), sum);
        }
    }

    // ------------------------------------------------------------------------------------ Lucene baseline

    void lucene() throws Exception {
        List<QueryLog.Entry> log = QueryLog.read(Path.of(req("queries")));
        Path luceneDir = Path.of(req("lucene-index"));
        StringBuilder sum = new StringBuilder("ShardSearch single node vs Lucene " + org.apache.lucene.util.Version.LATEST
                + ", same docs, mirrored analysis, BM25(1.2, 0.75), single thread, top 10, no stored-field fetch\n");
        if (!Files.exists(luceneDir.resolve("segments_1")) && opts.containsKey("dump")) {
            deleteTree(luceneDir);
            int threads = Integer.parseInt(opts.getOrDefault("threads", "8"));
            LuceneBaseline.BuildReport br = LuceneBaseline.build(Path.of(req("dump")), luceneDir, threads, 1024);
            sum.append(String.format("lucene indexing: %,d docs in %.1f s (%,.0f docs/s, %d threads), index %,d bytes%n",
                    br.docs(), br.seconds(), br.docs() / br.seconds(), threads, br.bytes()));
        }
        StringBuilder csv = new StringBuilder("engine,op," + Latency.csvHeader() + "\n");
        try (LuceneBaseline lucene = new LuceneBaseline(luceneDir);
             Index idx = Index.open(Path.of(req("index")).resolve("shard-0"))) {
            IndexSearcher ours = new IndexSearcher(idx.segments(), new Bm25Scorer());
            QueryParser parser = new QueryParser(new EnglishAnalyzer());
            sum.append(String.format("docs: shardsearch %,d, lucene %,d; index bytes: shardsearch %,d (incl. stored text), "
                    + "lucene %,d (no stored text)%n", idx.docCount(), lucene.numDocs(), idx.sizeBytes(), dirSize(luceneDir)));
            for (Operator op : Operator.values()) {
                boolean and = op == Operator.AND;
                for (int rep = 0; rep < 2; rep++) { // warm-up both
                    for (QueryLog.Entry e : log) {
                        ours.search(parser.parse(e.query(), op), 10);
                        lucene.searchRaw(lucene.parse(e.query(), and), 10);
                    }
                }
                Latency lo = new Latency();
                Latency ll = new Latency();
                for (QueryLog.Entry e : log) {
                    Query q = parser.parse(e.query(), op);
                    long t0 = System.nanoTime();
                    ours.search(q, 10);
                    lo.record(System.nanoTime() - t0);
                    org.apache.lucene.search.Query lq = lucene.parse(e.query(), and);
                    t0 = System.nanoTime();
                    lucene.searchRaw(lq, 10);
                    ll.record(System.nanoTime() - t0);
                }
                csv.append("shardsearch,").append(op).append(',').append(lo.csv()).append('\n');
                csv.append("lucene,").append(op).append(',').append(ll.csv()).append('\n');
                sum.append(String.format("%-3s shardsearch: %s%n%-3s lucene:      %s%n", op, lo.summary(), op, ll.summary()));
            }
            // ranking overlap
            StringBuilder ov = new StringBuilder("category,query,overlap_at_10,ours_n,lucene_n\n");
            Map<String, double[]> byCat = new TreeMap<>();
            double total = 0;
            int n = 0;
            int identical = 0;
            for (QueryLog.Entry e : log) {
                Query q = parser.parse(e.query(), Operator.OR);
                List<Long> a = new ArrayList<>();
                for (ScoredDoc d : ours.search(q, 10).hits()) {
                    a.add(d.globalId());
                }
                List<Long> b = lucene.search(lucene.parse(e.query(), false), 10);
                if (a.isEmpty() && b.isEmpty()) {
                    continue;
                }
                Set<Long> inter = new HashSet<>(a);
                inter.retainAll(new HashSet<>(b));
                double o = inter.size() / (double) Math.max(a.size(), b.size());
                total += o;
                n++;
                if (a.equals(b)) {
                    identical++;
                }
                byCat.computeIfAbsent(e.category(), k -> new double[2]);
                byCat.get(e.category())[0] += o;
                byCat.get(e.category())[1]++;
                ov.append(String.format("%s,\"%s\",%.2f,%d,%d%n", e.category(), e.query().replace("\"", "'"), o, a.size(), b.size()));
            }
            Files.writeString(out.resolve("lucene-overlap.csv"), ov.toString());
            sum.append(String.format("top-10 overlap with Lucene (OR): mean %.1f%% over %d queries; identical ordered top 10 on %d (%.1f%%)%n",
                    100 * total / n, n, identical, 100.0 * identical / n));
            for (var en : byCat.entrySet()) {
                sum.append(String.format("  %-8s mean overlap %.1f%% (%d queries)%n", en.getKey(),
                        100 * en.getValue()[0] / en.getValue()[1], (int) en.getValue()[1]));
            }
        }
        writeResult("lucene", csv.toString(), sum.toString());
    }

    // ------------------------------------------------------------------------------------ global vs local IDF

    void idf() throws Exception {
        List<QueryLog.Entry> log = QueryLog.read(Path.of(req("queries")));
        Path root = Path.of(req("index"));
        List<ReplicaSet> sets = new ArrayList<>();
        ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
        try (Stream<Path> s = Files.list(root)) {
            for (Path d : s.filter(p -> p.getFileName().toString().startsWith("shard-")).sorted().toList()) {
                ShardSearchService svc = new ShardSearchService(Index.open(d, false), d.getFileName().toString());
                sets.add(new ReplicaSet(svc.shardId(), List.of(new LocalShardClient(svc, exec))));
            }
        }
        Broker global = new Broker(sets, Broker.Config.defaults().withCacheEntries(0).withTimeout(10_000));
        Broker local = new Broker(sets, Broker.Config.defaults().withCacheEntries(0).withTimeout(10_000).withGlobalIdf(false));
        int differentSet = 0;
        int differentOrder = 0;
        int top1Changed = 0;
        double overlap = 0;
        int n = 0;
        for (QueryLog.Entry e : log) {
            SearchRequest r = request(e).withSnippets(false);
            List<Long> a = global.search(r).results().stream().map(SearchResponse.Result::id).toList();
            List<Long> b = local.search(r).results().stream().map(SearchResponse.Result::id).toList();
            if (a.isEmpty()) {
                continue;
            }
            n++;
            Set<Long> inter = new HashSet<>(a);
            inter.retainAll(new HashSet<>(b));
            overlap += inter.size() / (double) a.size();
            if (!new HashSet<>(a).equals(new HashSet<>(b))) {
                differentSet++;
            }
            if (!a.equals(b)) {
                differentOrder++;
            }
            if (!b.isEmpty() && !a.get(0).equals(b.get(0))) {
                top1Changed++;
            }
        }
        String sum = String.format("""
                Global vs local IDF on %d shards (%s), %d queries with results
                top-10 set differs:   %d (%.1f%%)
                top-10 order differs: %d (%.1f%%)
                top-1 differs:        %d (%.1f%%)
                mean top-10 overlap:  %.1f%%
                """, sets.size(), root, n, differentSet, 100.0 * differentSet / n, differentOrder, 100.0 * differentOrder / n,
                top1Changed, 100.0 * top1Changed / n, 100 * overlap / n);
        writeResult("idf", "shards,queries,set_differs,order_differs,top1_differs,mean_overlap\n"
                + String.format("%d,%d,%d,%d,%d,%.4f%n", sets.size(), n, differentSet, differentOrder, top1Changed, overlap / n), sum);
    }

    // ------------------------------------------------------------------------------------ http load (cluster)

    void httpLoad() throws Exception {
        List<QueryLog.Entry> log = QueryLog.read(Path.of(req("queries")));
        String url = req("url").replaceAll("/$", "");
        double seconds = Double.parseDouble(opts.getOrDefault("seconds", "60"));
        double warmup = Double.parseDouble(opts.getOrDefault("warmup", "15"));
        boolean cache = Boolean.parseBoolean(opts.getOrDefault("cache", "false"));
        String name = opts.getOrDefault("name", "http-load");
        StringBuilder csv = new StringBuilder("clients," + Latency.csvHeader() + ",errors,partial\n");
        StringBuilder sum = new StringBuilder("Closed-loop HTTP load against " + url + ", result cache "
                + (cache ? "on" : "off") + ", " + log.size() + "-query log, end-to-end latency at the client\n");
        for (String c : opts.getOrDefault("clients", "1,8,32").split(",")) {
            int clients = Integer.parseInt(c.trim());
            HttpLoad.Result r = HttpLoad.run(url, log, clients, seconds, warmup, cache);
            csv.append(clients).append(',').append(r.total().csv()).append(',').append(r.errors()).append(',')
                    .append(r.partial()).append('\n');
            sum.append(String.format("clients=%3d  %s  errors=%d partial=%d%n", clients, r.total().summary(), r.errors(),
                    r.partial()));
            Files.writeString(out.resolve(name + "-c" + clients + "-series.csv"), r.series());
            System.err.print(sum);
        }
        writeResult(name, csv.toString(), sum.toString());
    }

    // ------------------------------------------------------------------------------------ helpers

    static long dirSize(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
        }
    }

    static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) {
            return;
        }
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : s.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(x);
            }
        }
    }
}
