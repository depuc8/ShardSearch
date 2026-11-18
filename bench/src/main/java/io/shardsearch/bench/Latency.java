package io.shardsearch.bench;

import java.util.concurrent.TimeUnit;
import org.HdrHistogram.Histogram;

/** Latency histogram in microseconds plus a formatted summary. */
public final class Latency {

    final Histogram h = new Histogram(TimeUnit.SECONDS.toMicros(60), 3);
    long count;
    double wallSeconds;

    void record(long nanos) {
        h.recordValue(Math.max(1, Math.min(TimeUnit.NANOSECONDS.toMicros(nanos), TimeUnit.SECONDS.toMicros(60))));
        count++;
    }

    double p(double pct) {
        return h.getValueAtPercentile(pct) / 1000.0;
    }

    double mean() {
        return h.getMean() / 1000.0;
    }

    double qps() {
        return wallSeconds > 0 ? count / wallSeconds : 0;
    }

    String summary() {
        return String.format("n=%d p50=%.2fms p90=%.2fms p99=%.2fms max=%.2fms mean=%.2fms%s", count, p(50), p(90), p(99),
                h.getMaxValue() / 1000.0, mean(), wallSeconds > 0 ? String.format(" qps=%.0f", qps()) : "");
    }

    String csv() {
        return String.format("%d,%.3f,%.3f,%.3f,%.3f,%.3f,%.1f", count, p(50), p(90), p(99), h.getMaxValue() / 1000.0, mean(), qps());
    }

    static String csvHeader() {
        return "n,p50_ms,p90_ms,p99_ms,max_ms,mean_ms,qps";
    }
}
