package io.shardsearch.index;

import io.shardsearch.analysis.Analyzer;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Builds an index directory LSM-style: each indexing thread fills its own {@link MemoryIndex}
 * and flushes it as an immutable segment when it reaches its RAM budget; a background thread
 * merges small segments into larger ones (tiered: whenever {@code mergeFactor} segments of the
 * smallest size class exist, they are merged into one). {@link #close()} flushes what is left,
 * waits for merges, optionally force-merges, and commits the manifest.
 *
 * <p>{@link #addDocument} is safe to call from many threads at once.
 */
public final class IndexWriter implements Closeable {

    /** Tuning knobs. */
    public record Config(long ramBufferBytes, int mergeFactor, boolean backgroundMerges, int maxFinalSegments,
                         int shard, int shards) {
        public static Config defaults() {
            return new Config(256L << 20, 10, true, 1, 0, 1);
        }

        public Config withRamBufferMb(long mb) {
            return new Config(mb << 20, mergeFactor, backgroundMerges, maxFinalSegments, shard, shards);
        }

        public Config withMergeFactor(int f) {
            return new Config(ramBufferBytes, f, backgroundMerges, maxFinalSegments, shard, shards);
        }

        public Config withBackgroundMerges(boolean b) {
            return new Config(ramBufferBytes, mergeFactor, b, maxFinalSegments, shard, shards);
        }

        /** Segments left after close (0 = do not force-merge). */
        public Config withMaxFinalSegments(int n) {
            return new Config(ramBufferBytes, mergeFactor, backgroundMerges, n, shard, shards);
        }

        public Config withShard(int shard, int shards) {
            return new Config(ramBufferBytes, mergeFactor, backgroundMerges, maxFinalSegments, shard, shards);
        }
    }

    private final Path dir;
    private final Analyzer analyzer;
    private final Config config;
    private final ConcurrentHashMap<Thread, MemoryIndex> buffers = new ConcurrentHashMap<>();
    private final AtomicInteger segmentCounter = new AtomicInteger();
    private final AtomicLong docsAdded = new AtomicLong();
    private final AtomicLong flushNanos = new AtomicLong();
    private final AtomicLong mergeNanos = new AtomicLong();
    private final AtomicInteger merges = new AtomicInteger();
    private final List<SegmentInfo> live = new ArrayList<>();
    private final Set<String> merging = new HashSet<>();
    private final ExecutorService mergeExecutor;
    private final List<Future<?>> pendingMerges = new ArrayList<>();
    private volatile Throwable mergeFailure;
    private volatile int activeThreads = 1;

    public IndexWriter(Path dir, Analyzer analyzer, Config config) throws IOException {
        this.dir = dir;
        this.analyzer = analyzer;
        this.config = config;
        Files.createDirectories(dir);
        try (Stream<Path> s = Files.list(dir)) {
            if (s.findAny().isPresent()) {
                throw new IOException("index directory " + dir + " is not empty");
            }
        }
        this.mergeExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "segment-merger");
            t.setDaemon(true);
            return t;
        });
    }

    /** Tells the writer how many threads will index concurrently, to split the RAM budget. */
    public void setIndexingThreads(int n) {
        activeThreads = Math.max(1, n);
    }

    public void addDocument(IndexDocument doc) throws IOException {
        checkMergeFailure();
        MemoryIndex buf = buffers.computeIfAbsent(Thread.currentThread(), t -> new MemoryIndex(analyzer));
        buf.add(doc);
        docsAdded.incrementAndGet();
        if (buf.estimatedBytes() >= config.ramBufferBytes() / activeThreads) {
            buffers.remove(Thread.currentThread());
            flush(buf);
        }
    }

    public long docsAdded() {
        return docsAdded.get();
    }

    private String nextSegmentName() {
        return "_" + Integer.toString(segmentCounter.getAndIncrement(), 36);
    }

    private void flush(MemoryIndex buf) throws IOException {
        if (buf.isEmpty()) {
            return;
        }
        long t0 = System.nanoTime();
        SegmentInfo info = SegmentWriter.write(buf, dir, nextSegmentName());
        flushNanos.addAndGet(System.nanoTime() - t0);
        synchronized (this) {
            live.add(info);
        }
        if (config.backgroundMerges()) {
            maybeMerge();
        }
    }

    /** Tiered policy: merge mergeFactor segments whenever that many sit in the smallest size tier. */
    private synchronized void maybeMerge() {
        List<SegmentInfo> candidates = new ArrayList<>();
        for (SegmentInfo s : live) {
            if (!merging.contains(s.name())) {
                candidates.add(s);
            }
        }
        if (candidates.size() < config.mergeFactor()) {
            return;
        }
        candidates.sort(Comparator.comparingLong(SegmentInfo::sizeBytes));
        // only merge segments within 10x of the smallest, so big segments are not rewritten over and over
        long smallest = Math.max(1, candidates.get(0).sizeBytes());
        List<SegmentInfo> pick = new ArrayList<>();
        for (SegmentInfo s : candidates) {
            if (s.sizeBytes() <= smallest * 10 && pick.size() < config.mergeFactor()) {
                pick.add(s);
            }
        }
        if (pick.size() < config.mergeFactor()) {
            return;
        }
        submitMerge(pick);
    }

    private synchronized void submitMerge(List<SegmentInfo> pick) {
        for (SegmentInfo s : pick) {
            merging.add(s.name());
        }
        pendingMerges.add(mergeExecutor.submit(() -> {
            try {
                runMerge(pick);
            } catch (Throwable t) {
                mergeFailure = t;
            }
        }));
    }

    private void runMerge(List<SegmentInfo> pick) throws IOException {
        long t0 = System.nanoTime();
        List<DiskSegment> segs = new ArrayList<>();
        for (SegmentInfo s : pick) {
            segs.add(DiskSegment.open(dir.resolve(s.name()), false));
        }
        SegmentInfo merged = SegmentMerger.merge(segs, dir, nextSegmentName());
        synchronized (this) {
            live.removeAll(pick);
            live.add(merged);
            for (SegmentInfo s : pick) {
                merging.remove(s.name());
            }
        }
        for (SegmentInfo s : pick) {
            deleteRecursively(dir.resolve(s.name()));
        }
        merges.incrementAndGet();
        mergeNanos.addAndGet(System.nanoTime() - t0);
        if (config.backgroundMerges()) {
            maybeMerge();
        }
    }

    private void checkMergeFailure() throws IOException {
        Throwable t = mergeFailure;
        if (t != null) {
            throw new IOException("background merge failed", t);
        }
    }

    private void waitForMerges() throws IOException {
        while (true) {
            Future<?> f;
            synchronized (this) {
                if (pendingMerges.isEmpty()) {
                    break;
                }
                f = pendingMerges.remove(0);
            }
            try {
                f.get();
            } catch (Exception e) {
                throw new IOException(e);
            }
        }
        checkMergeFailure();
    }

    /** Flushes every buffer, finishes merges, force-merges if configured, writes the manifest. */
    @Override
    public void close() throws IOException {
        for (MemoryIndex buf : new ArrayList<>(buffers.values())) {
            flush(buf);
        }
        buffers.clear();
        waitForMerges();
        int max = config.maxFinalSegments();
        if (max > 0) {
            List<SegmentInfo> all;
            synchronized (this) {
                all = new ArrayList<>(live);
            }
            if (all.size() > max) {
                all.sort(Comparator.comparingLong(SegmentInfo::sizeBytes));
                submitMerge(all.subList(0, all.size() - max + 1));
                waitForMerges();
            }
        }
        mergeExecutor.shutdown();
        try {
            mergeExecutor.awaitTermination(1, TimeUnit.HOURS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        List<String> names = new ArrayList<>();
        long docs = 0;
        synchronized (this) {
            live.sort(Comparator.comparing(SegmentInfo::name));
            for (SegmentInfo s : live) {
                names.add(s.name());
                docs += s.docCount();
            }
        }
        new IndexManifest(analyzer.id(), config.shard(), config.shards(), docs, names).write(dir);
    }

    public synchronized List<SegmentInfo> liveSegments() {
        return List.copyOf(live);
    }

    public long flushMillis() {
        return flushNanos.get() / 1_000_000;
    }

    public long mergeMillis() {
        return mergeNanos.get() / 1_000_000;
    }

    public int mergeCount() {
        return merges.get();
    }

    static void deleteRecursively(Path p) {
        if (!Files.exists(p)) {
            return;
        }
        try (Stream<Path> s = Files.walk(p)) {
            s.sorted(Comparator.reverseOrder()).forEach(x -> {
                try {
                    Files.delete(x);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
