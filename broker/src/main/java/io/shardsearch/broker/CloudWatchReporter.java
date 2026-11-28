package io.shardsearch.broker;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.HdrHistogram.Histogram;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.MetricDatum;
import software.amazon.awssdk.services.cloudwatch.model.PutMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit;

/**
 * Publishes the broker's metrics to CloudWatch once per interval: latency percentiles of the
 * queries in that interval (from the HdrHistogram), query count, partial results, errors, cache
 * hits, and how many replicas are currently marked healthy. Credentials and region come from the
 * default AWS chain (the EC2 instance role in the cluster).
 */
public final class CloudWatchReporter implements AutoCloseable {

    private final CloudWatchClient cw;
    private final String namespace;
    private final List<Dimension> dims;
    private final Broker broker;
    private final ScheduledExecutorService timer;
    private long lastQueries;
    private long lastPartials;
    private long lastErrors;
    private long lastCacheHits;

    public CloudWatchReporter(Broker broker, String namespace, String cluster, long intervalSeconds) {
        this.cw = CloudWatchClient.builder().httpClient(UrlConnectionHttpClient.create()).build();
        this.namespace = namespace;
        this.dims = List.of(Dimension.builder().name("Cluster").value(cluster).build());
        this.broker = broker;
        this.timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cloudwatch-reporter");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleAtFixedRate(this::publishSafely, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
    }

    private void publishSafely() {
        try {
            publish();
        } catch (RuntimeException e) {
            System.err.println("cloudwatch publish failed: " + e.getMessage());
        }
    }

    void publish() {
        BrokerMetrics m = broker.metrics();
        Histogram h = m.snapshotInterval();
        Instant now = Instant.now();
        List<MetricDatum> data = new ArrayList<>();
        long q = m.queries();
        long p = m.partials();
        long e = m.errors();
        long c = m.cacheHits();
        data.add(datum("Queries", q - lastQueries, StandardUnit.COUNT, now));
        data.add(datum("PartialResults", p - lastPartials, StandardUnit.COUNT, now));
        data.add(datum("Errors", e - lastErrors, StandardUnit.COUNT, now));
        data.add(datum("CacheHits", c - lastCacheHits, StandardUnit.COUNT, now));
        lastQueries = q;
        lastPartials = p;
        lastErrors = e;
        lastCacheHits = c;
        if (h.getTotalCount() > 0) {
            data.add(datum("LatencyP50", h.getValueAtPercentile(50) / 1000.0, StandardUnit.MILLISECONDS, now));
            data.add(datum("LatencyP99", h.getValueAtPercentile(99) / 1000.0, StandardUnit.MILLISECONDS, now));
            data.add(datum("LatencyMax", h.getMaxValue() / 1000.0, StandardUnit.MILLISECONDS, now));
        }
        long healthy = 0;
        long total = 0;
        for (ReplicaSet rs : broker.shards()) {
            for (ReplicaSet.ReplicaState st : rs.states()) {
                total++;
                if (st.healthy()) {
                    healthy++;
                }
            }
        }
        data.add(datum("HealthyReplicas", healthy, StandardUnit.COUNT, now));
        data.add(datum("UnhealthyReplicas", total - healthy, StandardUnit.COUNT, now));
        cw.putMetricData(PutMetricDataRequest.builder().namespace(namespace).metricData(data).build());
    }

    private MetricDatum datum(String name, double value, StandardUnit unit, Instant ts) {
        return MetricDatum.builder().metricName(name).value(value).unit(unit).timestamp(ts).dimensions(dims).build();
    }

    @Override
    public void close() {
        timer.shutdownNow();
        cw.close();
    }
}
