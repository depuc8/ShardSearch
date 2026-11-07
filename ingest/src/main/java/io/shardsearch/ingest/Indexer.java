package io.shardsearch.ingest;

import io.shardsearch.analysis.Analyzer;
import io.shardsearch.analysis.EnglishAnalyzer;
import io.shardsearch.index.DiskSegment;
import io.shardsearch.index.Index;
import io.shardsearch.index.IndexDocument;
import io.shardsearch.index.IndexWriter;
import io.shardsearch.index.SegmentFormat;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The offline indexer: stream the dump once, route each article to shard
 * {@code pageId mod S} (document partitioning), and build one index directory per shard with
 * {@code T} indexing threads. Writes {@code shard-<s>/} directories plus {@code index-report.txt}.
 *
 * <pre>
 *   index --dump simplewiki.xml.bz2 --out segments/ --shards 4 [--threads 8] [--ram-mb 1024]
 *         [--limit N] [--max-segments 1]
 *   index-stats --index segments/shard-0 [--raw-bytes N]
 * </pre>
 */
public final class Indexer {

    private static final IndexDocument POISON = new IndexDocument(-1, "", "");

    /** Results of one indexing run. */
    public record Report(long docs, long rawTextBytes, int shards, int threads, double seconds,
                         long flushMillis, long mergeMillis, int merges, long indexBytes) {
        public double docsPerSecond() {
            return docs / seconds;
        }
    }

    private Indexer() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("usage: index --dump <file> --out <dir> [--shards S] [--threads T] [--ram-mb M] "
                    + "[--limit N] [--max-segments K]\n       index-stats --index <dir> [--raw-bytes N]");
            System.exit(2);
        }
        Map<String, String> opts = parseOpts(args, 1);
        switch (args[0]) {
            case "index" -> {
                Report r = run(Path.of(req(opts, "dump")), Path.of(req(opts, "out")),
                        Integer.parseInt(opts.getOrDefault("shards", "1")),
                        Integer.parseInt(opts.getOrDefault("threads", Integer.toString(Runtime.getRuntime().availableProcessors()))),
                        Long.parseLong(opts.getOrDefault("ram-mb", "1024")),
                        Long.parseLong(opts.getOrDefault("limit", Long.toString(Long.MAX_VALUE))),
                        Integer.parseInt(opts.getOrDefault("max-segments", "1")));
                System.out.println(describe(r));
                Files.writeString(Path.of(req(opts, "out")).resolve("index-report.txt"), describe(r));
            }
            case "index-stats" -> {
                Path dir = Path.of(req(opts, "index"));
                long raw = Long.parseLong(opts.getOrDefault("raw-bytes", "0"));
                System.out.println(sizeBreakdown(dir, raw));
            }
            default -> {
                System.err.println("unknown command " + args[0]);
                System.exit(2);
            }
        }
    }

    static Map<String, String> parseOpts(String[] args, int from) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = from; i < args.length; i++) {
            if (!args[i].startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException("expected --key value, got " + args[i]);
            }
            m.put(args[i].substring(2), args[++i]);
        }
        return m;
    }

    private static String req(Map<String, String> opts, String k) {
        String v = opts.get(k);
        if (v == null) {
            throw new IllegalArgumentException("missing --" + k);
        }
        return v;
    }

    /** Indexes a dump into {@code shards} shard directories under {@code out}. */
    public static Report run(Path dump, Path out, int shards, int threads, long ramMb, long limit, int maxSegments)
            throws Exception {
        try (WikiDumpReader reader = WikiDumpReader.open(dump, false).rawText()) {
            Iterator<IndexDocument> docs = new Iterator<>() {
                long n;

                @Override
                public boolean hasNext() {
                    return n < limit && reader.hasNext();
                }

                @Override
                public IndexDocument next() {
                    n++;
                    WikiDocument d = reader.next();
                    return new IndexDocument(d.pageId(), d.title(), d.text());
                }
            };
            return run(docs, out, shards, threads, ramMb, maxSegments, new EnglishAnalyzer(), true);
        }
    }

    /** Indexes any document stream; the core used by the CLI, benchmarks and tests. */
    public static Report run(Iterator<IndexDocument> docs, Path out, int shards, int threads, long ramMb,
                             int maxSegments, Analyzer analyzer) throws Exception {
        return run(docs, out, shards, threads, ramMb, maxSegments, analyzer, false);
    }

    /**
     * @param cleanWikitext if true, document text is raw wikitext and is cleaned on the worker
     *                      threads (the parser thread only does XML)
     */
    public static Report run(Iterator<IndexDocument> docs, Path out, int shards, int threads, long ramMb,
                             int maxSegments, Analyzer analyzer, boolean cleanWikitext) throws Exception {
        long t0 = System.nanoTime();
        Files.createDirectories(out);
        IndexWriter[] writers = new IndexWriter[shards];
        for (int s = 0; s < shards; s++) {
            IndexWriter.Config cfg = IndexWriter.Config.defaults()
                    .withRamBufferMb(Math.max(1, ramMb / shards))
                    .withMaxFinalSegments(maxSegments)
                    .withShard(s, shards);
            writers[s] = new IndexWriter(shardDir(out, s), analyzer, cfg);
            writers[s].setIndexingThreads(threads);
        }
        BlockingQueue<IndexDocument> queue = new ArrayBlockingQueue<>(4096);
        AtomicLong rawBytes = new AtomicLong();
        AtomicLong indexed = new AtomicLong();
        List<Thread> workers = new ArrayList<>();
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int t = 0; t < threads; t++) {
            Thread w = new Thread(() -> {
                try {
                    while (true) {
                        IndexDocument d = queue.take();
                        if (d == POISON) {
                            return;
                        }
                        if (cleanWikitext) {
                            String text = WikiTextCleaner.clean(d.text());
                            if (text.isEmpty()) {
                                continue;
                            }
                            d = new IndexDocument(d.globalId(), d.title(), text);
                        }
                        indexed.incrementAndGet();
                        rawBytes.addAndGet(d.title().getBytes(StandardCharsets.UTF_8).length
                                + d.text().getBytes(StandardCharsets.UTF_8).length);
                        writers[(int) Math.floorMod(d.globalId(), (long) shards)].addDocument(d);
                    }
                } catch (Throwable e) {
                    failures.add(e);
                }
            }, "indexer-" + t);
            w.start();
            workers.add(w);
        }
        long n = 0;
        while (docs.hasNext()) {
            if (!failures.isEmpty()) {
                break;
            }
            queue.put(docs.next());
            if (++n % 50_000 == 0) {
                System.err.printf("  queued %,d docs (%.0f s)%n", n, (System.nanoTime() - t0) / 1e9);
            }
        }
        for (int t = 0; t < threads; t++) {
            queue.put(POISON);
        }
        for (Thread w : workers) {
            w.join();
        }
        if (!failures.isEmpty()) {
            throw new IOException("indexing failed", failures.get(0));
        }
        long flush = 0;
        long merge = 0;
        int merges = 0;
        for (IndexWriter w : writers) {
            w.close();
            flush += w.flushMillis();
            merge += w.mergeMillis();
            merges += w.mergeCount();
        }
        double secs = (System.nanoTime() - t0) / 1e9;
        long bytes = 0;
        for (int s = 0; s < shards; s++) {
            try (Index idx = Index.open(shardDir(out, s), false)) {
                bytes += idx.sizeBytes();
            }
        }
        return new Report(indexed.get(), rawBytes.get(), shards, threads, secs, flush, merge, merges, bytes);
    }

    public static Path shardDir(Path out, int shard) {
        return out.resolve("shard-" + shard);
    }

    public static String describe(Report r) {
        return String.format("""
                documents:        %,d
                raw text:         %,d bytes (UTF-8 title + body)
                shards:           %d
                indexing threads: %d
                elapsed:          %.1f s  (%,.0f docs/s)
                flush time:       %,d ms (summed over threads)
                merge time:       %,d ms in %d merges (background)
                index size:       %,d bytes (%.1f%% of raw text, incl. compressed doc store)
                """, r.docs(), r.rawTextBytes(), r.shards(), r.threads(), r.seconds(), r.docsPerSecond(),
                r.flushMillis(), r.mergeMillis(), r.merges(), r.indexBytes(), 100.0 * r.indexBytes() / Math.max(1, r.rawTextBytes()));
    }

    /**
     * Index size by component, plus what the postings would take uncompressed (4-byte docIDs,
     * freqs and positions) for the compression experiment.
     */
    public static String sizeBreakdown(Path indexDir, long rawTextBytes) throws IOException {
        Map<String, Long> files = new LinkedHashMap<>();
        long postings = 0;
        long docs = 0;
        long ttf = 0;
        long terms = 0;
        long numDocs = 0;
        try (Index idx = Index.open(indexDir, false)) {
            for (DiskSegment s : idx.segments()) {
                numDocs += s.docCount();
                for (String f : SegmentFormat.DATA_FILES) {
                    files.merge(f, Files.size(s.directory().resolve(f)), Long::sum);
                }
                terms += s.termCount();
                for (Iterator<String> it = s.terms(); it.hasNext(); ) {
                    var ti = s.termInfo(it.next());
                    postings += ti.docFreq();
                    ttf += ti.totalTermFreq();
                }
            }
        }
        docs = numDocs;
        long uncompressedDocFreq = postings * 8;       // int docID + int freq
        long uncompressedPositions = ttf * 4;          // int per position
        long vbyteDocFreq = files.get(SegmentFormat.DOCS);
        long vbytePositions = files.get(SegmentFormat.POSITIONS);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("documents:                %,d%n", docs));
        sb.append(String.format("distinct terms (sum/seg): %,d%n", terms));
        sb.append(String.format("postings (doc,term) pairs:%,d%n", postings));
        sb.append(String.format("token occurrences:        %,d%n", ttf));
        if (rawTextBytes > 0) {
            sb.append(String.format("raw text:                 %,d bytes%n", rawTextBytes));
        }
        sb.append(String.format("docs+freqs uncompressed:  %,d bytes%n", uncompressedDocFreq));
        sb.append(String.format("docs+freqs gap+vbyte:     %,d bytes (%.2fx smaller)%n", vbyteDocFreq,
                (double) uncompressedDocFreq / vbyteDocFreq));
        sb.append(String.format("positions uncompressed:   %,d bytes%n", uncompressedPositions));
        sb.append(String.format("positions gap+vbyte:      %,d bytes (%.2fx smaller)%n", vbytePositions,
                (double) uncompressedPositions / Math.max(1, vbytePositions)));
        long total = 0;
        for (Map.Entry<String, Long> e : files.entrySet()) {
            sb.append(String.format("  %-14s %,15d bytes%n", e.getKey(), e.getValue()));
            total += e.getValue();
        }
        sb.append(String.format("  %-14s %,15d bytes%n", "total", total));
        if (rawTextBytes > 0) {
            long inverted = total - files.get(SegmentFormat.STORE) - files.get(SegmentFormat.STORE_INDEX);
            sb.append(String.format("inverted index (no store) = %.1f%% of raw text; with store = %.1f%%%n",
                    100.0 * inverted / rawTextBytes, 100.0 * total / rawTextBytes));
        }
        return sb.toString();
    }
}
