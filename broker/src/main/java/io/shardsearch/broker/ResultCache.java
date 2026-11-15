package io.shardsearch.broker;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * LRU cache of complete (non-partial) responses, keyed by the analysed query. The index does not
 * change while serving, so entries never go stale; only capacity evicts them. Query logs are
 * heavily skewed, so a small cache absorbs a large share of traffic.
 */
public final class ResultCache {

    private final int capacity;
    private final LinkedHashMap<String, SearchResponse> map;
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();

    public ResultCache(int capacity) {
        this.capacity = capacity;
        this.map = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, SearchResponse> eldest) {
                return size() > ResultCache.this.capacity;
            }
        };
    }

    public SearchResponse get(String key) {
        if (capacity <= 0) {
            return null;
        }
        SearchResponse r;
        synchronized (map) {
            r = map.get(key);
        }
        (r == null ? misses : hits).incrementAndGet();
        return r;
    }

    public void put(String key, SearchResponse value) {
        if (capacity <= 0) {
            return;
        }
        synchronized (map) {
            map.put(key, value);
        }
    }

    public int size() {
        synchronized (map) {
            return map.size();
        }
    }

    public void clear() {
        synchronized (map) {
            map.clear();
        }
    }

    public long hits() {
        return hits.get();
    }

    public long misses() {
        return misses.get();
    }
}
