package io.shardsearch.shard;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Test hooks for failure experiments: add latency to a fraction of requests, or fail them.
 * Mutable at runtime so a test can make a healthy replica slow mid-run.
 */
public final class FaultInjector {

    private volatile long delayMillis;
    private volatile double delayProbability = 1.0;
    private volatile double failProbability;

    public void setDelay(long millis, double probability) {
        this.delayMillis = millis;
        this.delayProbability = probability;
    }

    public void setFailProbability(double p) {
        this.failProbability = p;
    }

    public void clear() {
        delayMillis = 0;
        failProbability = 0;
    }

    /** Sleeps and/or throws according to the current settings. */
    public void apply() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        if (failProbability > 0 && r.nextDouble() < failProbability) {
            throw new IllegalStateException("injected failure");
        }
        long d = delayMillis;
        if (d > 0 && r.nextDouble() < delayProbability) {
            try {
                Thread.sleep(d);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public String toString() {
        return "delay=" + delayMillis + "ms@" + delayProbability + " fail=" + failProbability;
    }
}
