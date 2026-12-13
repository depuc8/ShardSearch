package io.shardsearch.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Closed-loop HTTP load against a running broker (the cluster on EC2): {@code clients} threads
 * replay the query log through {@code GET /api/search}, each sending its next query as soon as
 * the previous answer arrives. Records end-to-end latency per query in HdrHistogram, plus a
 * per-second time series of throughput, p99, errors and partial results, so a replica killed
 * mid-run shows up as a spike (or not) in the series.
 */
final class HttpLoad {

    record Result(Latency total, String series, long errors, long partial) {
    }

    private HttpLoad() {
    }

    static Result run(String baseUrl, List<QueryLog.Entry> log, int clients, double seconds, double warmupSeconds,
                      boolean cache) throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newFixedThreadPool(Math.max(4, clients))).build();
        ObjectMapper json = new ObjectMapper();
        AtomicInteger next = new AtomicInteger();
        int windows = (int) Math.ceil(seconds);
        Latency[] perSecond = new Latency[windows];
        long[] errors = new long[windows];
        long[] partial = new long[windows];
        for (int i = 0; i < windows; i++) {
            perSecond[i] = new Latency();
        }
        Latency total = new Latency();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicBoolean measuring = new AtomicBoolean(warmupSeconds <= 0);
        long[] t0 = {System.nanoTime()};
        ExecutorService ex = Executors.newFixedThreadPool(clients);
        List<Future<?>> fs = new ArrayList<>();
        for (int c = 0; c < clients; c++) {
            fs.add(ex.submit(() -> {
                while (!stop.get()) {
                    QueryLog.Entry e = log.get(Math.floorMod(next.getAndIncrement(), log.size()));
                    String url = baseUrl + "/api/search?k=10&cache=" + cache + "&q="
                            + URLEncoder.encode(e.query(), StandardCharsets.UTF_8);
                    long s = System.nanoTime();
                    boolean err = false;
                    boolean part = false;
                    try {
                        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url))
                                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
                        if (r.statusCode() != 200) {
                            err = true;
                        } else {
                            JsonNode n = json.readTree(r.body());
                            part = n.path("partial").asBoolean(false);
                        }
                    } catch (Exception x) {
                        err = true;
                    }
                    long end = System.nanoTime();
                    if (!measuring.get()) {
                        continue;
                    }
                    int w = (int) (TimeUnit.NANOSECONDS.toSeconds(end - t0[0]));
                    synchronized (total) {
                        if (!err) {
                            total.record(end - s);
                        }
                        if (w < windows) {
                            if (!err) {
                                perSecond[w].record(end - s);
                            }
                            if (err) {
                                errors[w]++;
                            }
                            if (part) {
                                partial[w]++;
                            }
                        }
                    }
                }
            }));
        }
        if (warmupSeconds > 0) {
            System.err.printf("warming up %.0f s...%n", warmupSeconds);
            Thread.sleep((long) (warmupSeconds * 1000));
            t0[0] = System.nanoTime();
            measuring.set(true);
        }
        System.err.printf("measuring %.0f s with %d clients against %s%n", seconds, clients, baseUrl);
        Thread.sleep((long) (seconds * 1000));
        stop.set(true);
        for (Future<?> f : fs) {
            f.get();
        }
        ex.shutdown();
        total.wallSeconds = seconds;
        StringBuilder series = new StringBuilder("t_s,queries,errors,partial,p50_ms,p99_ms,max_ms\n");
        long e = 0;
        long p = 0;
        for (int w = 0; w < windows; w++) {
            Latency l = perSecond[w];
            series.append(String.format("%d,%d,%d,%d,%.3f,%.3f,%.3f%n", w, l.count + errors[w], errors[w], partial[w],
                    l.p(50), l.p(99), l.h.getMaxValue() / 1000.0));
            e += errors[w];
            p += partial[w];
        }
        return new Result(total, series.toString(), e, p);
    }
}
