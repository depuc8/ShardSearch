package io.shardsearch.broker;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Pings every replica of every shard on a fixed interval. A replica that answers (with the shard
 * id it is supposed to serve) is marked healthy; one that does not is marked down and only gets
 * traffic once every healthy replica of its shard has failed. Failed queries mark replicas down
 * immediately, so the checker's main job is bringing recovered replicas back.
 */
public final class HealthChecker implements AutoCloseable {

    private final ScheduledExecutorService timer;

    public HealthChecker(List<ReplicaSet> shards, long intervalMillis, long timeoutMillis) {
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "health-checker");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            for (ReplicaSet rs : shards) {
                try {
                    rs.checkHealth(timeoutMillis);
                } catch (RuntimeException e) {
                    // keep checking the others
                }
            }
        }, 0, intervalMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
