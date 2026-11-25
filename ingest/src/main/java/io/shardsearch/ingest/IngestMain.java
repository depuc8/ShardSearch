package io.shardsearch.ingest;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

/**
 * Command-line entry point for the ingestion step.
 *
 * <pre>
 *   ingest stats   &lt;dump&gt; [--raw]                 one streaming pass, prints counts and throughput
 *                                                 (--raw: XML parsing only, no wikitext cleaning)
 *   ingest extract &lt;dump&gt; &lt;out.jsonl[.gz]&gt; [--links] [--limit N]
 *                                                 writes one JSON object per article (used by Spark)
 * </pre>
 */
public final class IngestMain {

    private IngestMain() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            usage();
            return;
        }
        switch (args[0]) {
            case "stats" -> stats(Path.of(args[1]), args.length > 2 && args[2].equals("--raw"));
            case "extract" -> {
                if (args.length < 3) {
                    usage();
                    return;
                }
                boolean links = false;
                long limit = Long.MAX_VALUE;
                for (int i = 3; i < args.length; i++) {
                    switch (args[i]) {
                        case "--links" -> links = true;
                        case "--limit" -> limit = Long.parseLong(args[++i]);
                        default -> throw new IllegalArgumentException("unknown flag " + args[i]);
                    }
                }
                extract(Path.of(args[1]), Path.of(args[2]), links, limit);
            }
            default -> usage();
        }
    }

    private static void usage() {
        System.err.println("usage: ingest stats <dump> | ingest extract <dump> <out.jsonl[.gz]> [--links] [--limit N]");
    }

    static void stats(Path dump, boolean raw) throws IOException {
        long t0 = System.nanoTime();
        long docs = 0;
        long chars = 0;
        long maxLen = 0;
        try (WikiDumpReader reader = raw ? WikiDumpReader.open(dump, false).rawText() : WikiDumpReader.open(dump, false)) {
            while (reader.hasNext()) {
                WikiDocument d = reader.next();
                docs++;
                chars += d.text().length();
                maxLen = Math.max(maxLen, d.text().length());
                if (docs % 50_000 == 0) {
                    System.err.printf("  %,d articles...%n", docs);
                }
            }
            double secs = (System.nanoTime() - t0) / 1e9;
            Runtime rt = Runtime.getRuntime();
            System.out.printf("pages seen:            %,d%n", reader.pagesSeen());
            System.out.printf("articles:              %,d%n", docs);
            System.out.printf("redirects skipped:     %,d%n", reader.redirectsSkipped());
            System.out.printf("other namespaces:      %,d%n", reader.otherNamespaceSkipped());
            System.out.printf("clean text chars:      %,d (avg %,d, max %,d)%n", chars, docs == 0 ? 0 : chars / docs, maxLen);
            System.out.printf("elapsed:               %.1f s (%,.0f articles/s)%n", secs, docs / secs);
            System.out.printf("heap used at end:      %,d MB (max %,d MB)%n",
                    (rt.totalMemory() - rt.freeMemory()) >> 20, rt.maxMemory() >> 20);
        }
    }

    static void extract(Path dump, Path out, boolean links, long limit) throws IOException {
        long n = 0;
        try (WikiDumpReader reader = WikiDumpReader.open(dump, links);
             OutputStream os = openOut(out);
             JsonGenerator gen = new JsonFactory().createGenerator(os)) {
            gen.setRootValueSeparator(new com.fasterxml.jackson.core.io.SerializedString("\n"));
            while (reader.hasNext() && n < limit) {
                WikiDocument d = reader.next();
                gen.writeStartObject();
                gen.writeNumberField("id", d.pageId());
                gen.writeStringField("title", d.title());
                gen.writeStringField("text", d.text());
                if (links) {
                    gen.writeArrayFieldStart("links");
                    for (String l : d.links()) {
                        gen.writeString(l);
                    }
                    gen.writeEndArray();
                }
                gen.writeEndObject();
                n++;
            }
            gen.writeRaw('\n');
        }
        System.out.printf("wrote %,d articles to %s%n", n, out);
    }

    private static OutputStream openOut(Path out) throws IOException {
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        OutputStream os = new BufferedOutputStream(Files.newOutputStream(out), 1 << 20);
        return out.getFileName().toString().endsWith(".gz") ? new GZIPOutputStream(os, 1 << 16) : os;
    }
}
