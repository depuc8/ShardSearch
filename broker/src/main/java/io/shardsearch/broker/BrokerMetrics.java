package io.shardsearch.broker;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;

/**
 * Query latency (HdrHistogram, microsecond resolution, lock-free recording) and counters.
 * {@link #snapshotInterval()} returns the histogram since the previous call, which is what the
 * CloudWatch reporter publishes; {@link #cumulative()} covers the broker's whole lifetime.
 */
public final class BrokerMetrics {

    private final Recorder recorder = new Recorder(TimeUnit.SECONDS.toMicros(60), 3);
    private final Histogram cumulative = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);
    private final AtomicLong queries = new AtomicLong();
    private final AtomicLong partials = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private final AtomicLong cacheHits = new AtomicLong();
    private Histogram intervalScratch;

    public void record(long nanos, boolean partial, boolean cached) {
        recorder.recordValue(Math.min(TimeUnit.NANOSECONDS.toMicros(nanos), TimeUnit.SECONDS.toMicros(60)));
        queries.incrementAndGet();
        if (partial) {
            partials.incrementAndGet();
        }
        if (cached) {
            cacheHits.incrementAndGet();
        }
    }

    public void recordError() {
        errors.incrementAndGet();
    }

    /** Latency histogram (microseconds) since the previous call. */
    public synchronized Histogram snapshotInterval() {
        intervalScratch = recorder.getIntervalHistogram(intervalScratch);
        cumulative.add(intervalScratch);
        return intervalScratch.copy();
    }

    public synchronized Histogram cumulative() {
        snapshotInterval();
        return cumulative.copy();
    }

    public long queries() {
        return queries.get();
    }

    public long partials() {
        return partials.get();
    }

    public long errors() {
        return errors.get();
    }

    public long cacheHits() {
        return cacheHits.get();
    }

    /** JSON-friendly summary for the /api/metrics endpoint. */
    public Map<String, Object> summary() {
        Histogram h = cumulative();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("queries", queries.get());
        m.put("errors", errors.get());
        m.put("partial", partials.get());
        m.put("cacheHits", cacheHits.get());
        m.put("p50Ms", h.getValueAtPercentile(50) / 1000.0);
        m.put("p90Ms", h.getValueAtPercentile(90) / 1000.0);
        m.put("p99Ms", h.getValueAtPercentile(99) / 1000.0);
        m.put("p999Ms", h.getValueAtPercentile(99.9) / 1000.0);
        m.put("maxMs", h.getMaxValue() / 1000.0);
        m.put("meanMs", h.getMean() / 1000.0);
        return m;
    }
}
