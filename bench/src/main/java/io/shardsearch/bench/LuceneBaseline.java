package io.shardsearch.bench;

import io.shardsearch.ingest.WikiDocument;
import io.shardsearch.ingest.WikiDumpReader;
import io.shardsearch.ingest.WikiTextCleaner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.core.LowerCaseFilter;
import org.apache.lucene.analysis.core.StopFilter;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.en.EnglishPossessiveFilter;
import org.apache.lucene.analysis.en.PorterStemFilter;
import org.apache.lucene.analysis.miscellaneous.ASCIIFoldingFilter;
import org.apache.lucene.analysis.standard.StandardTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.PhraseQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.MMapDirectory;

/**
 * The Lucene baseline: the same documents, an analysis chain built to mirror ShardSearch's
 * (tokenize, possessive, ASCII folding, lowercase, the same 33 stop words, Porter), and
 * BM25(k1=1.2, b=0.75). Used only for comparison, never inside the engine.
 */
public final class LuceneBaseline implements AutoCloseable {

    /** Analysis chain mirroring io.shardsearch.analysis.EnglishAnalyzer. */
    public static Analyzer analyzer() {
        return new Analyzer() {
            @Override
            protected TokenStreamComponents createComponents(String fieldName) {
                Tokenizer t = new StandardTokenizer();
                TokenStream ts = new EnglishPossessiveFilter(t);
                ts = new ASCIIFoldingFilter(ts);
                ts = new LowerCaseFilter(ts);
                ts = new StopFilter(ts, EnglishAnalyzer.ENGLISH_STOP_WORDS_SET);
                ts = new PorterStemFilter(ts);
                return new TokenStreamComponents(t, ts);
            }
        };
    }

    /** Indexing results. */
    public record BuildReport(long docs, double seconds, long bytes) {
    }

    private final Directory dir;
    private final DirectoryReader reader;
    private final IndexSearcher searcher;
    private final Analyzer analyzer = analyzer();

    public LuceneBaseline(Path indexDir) throws IOException {
        dir = new MMapDirectory(indexDir);
        reader = DirectoryReader.open(dir);
        searcher = new IndexSearcher(reader);
        searcher.setSimilarity(new BM25Similarity(1.2f, 0.75f));
    }

    /** Indexes the dump with {@code threads} threads (same split as the engine: XML on one, the rest on workers). */
    public static BuildReport build(Path dump, Path out, int threads, long ramMb) throws Exception {
        long t0 = System.nanoTime();
        Files.createDirectories(out);
        IndexWriterConfig cfg = new IndexWriterConfig(analyzer())
                .setSimilarity(new BM25Similarity(1.2f, 0.75f))
                .setRAMBufferSizeMB(ramMb)
                .setOpenMode(IndexWriterConfig.OpenMode.CREATE);
        AtomicLong docs = new AtomicLong();
        try (Directory d = new MMapDirectory(out);
             org.apache.lucene.index.IndexWriter w = new org.apache.lucene.index.IndexWriter(d, cfg);
             WikiDumpReader reader = WikiDumpReader.open(dump, false).rawText()) {
            BlockingQueue<WikiDocument> q = new ArrayBlockingQueue<>(4096);
            WikiDocument poison = new WikiDocument(-1, "", "");
            List<Thread> ws = new ArrayList<>();
            List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
            for (int i = 0; i < threads; i++) {
                Thread t = new Thread(() -> {
                    try {
                        while (true) {
                            WikiDocument wd = q.take();
                            if (wd == poison) {
                                return;
                            }
                            String text = WikiTextCleaner.clean(wd.text());
                            if (text.isEmpty()) {
                                continue;
                            }
                            Document doc = new Document();
                            doc.add(new StoredField("id", wd.pageId()));
                            doc.add(new TextField("body", wd.title() + "\n" + text, Field.Store.NO));
                            w.addDocument(doc);
                            docs.incrementAndGet();
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    }
                });
                t.start();
                ws.add(t);
            }
            while (reader.hasNext()) {
                q.put(reader.next());
            }
            for (int i = 0; i < threads; i++) {
                q.put(poison);
            }
            for (Thread t : ws) {
                t.join();
            }
            if (!errors.isEmpty()) {
                throw new IOException(errors.get(0));
            }
            w.forceMerge(1);
            w.commit();
        }
        double secs = (System.nanoTime() - t0) / 1e9;
        long bytes;
        try (Stream<Path> s = Files.list(out)) {
            bytes = s.mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
        }
        return new BuildReport(docs.get(), secs, bytes);
    }

    /** Builds the Lucene equivalent of a ShardSearch query string ("phrases" and keywords). */
    public Query parse(String input, boolean and) throws IOException {
        BooleanQuery.Builder b = new BooleanQuery.Builder();
        StringBuilder loose = new StringBuilder();
        int i = 0;
        while (i < input.length()) {
            char c = input.charAt(i);
            if (c == '"') {
                int close = input.indexOf('"', i + 1);
                String phrase = close < 0 ? input.substring(i + 1) : input.substring(i + 1, close);
                i = close < 0 ? input.length() : close + 1;
                PhraseQuery.Builder pb = new PhraseQuery.Builder();
                int n = 0;
                try (TokenStream ts = analyzer.tokenStream("body", phrase)) {
                    CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
                    var posInc = ts.addAttribute(org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute.class);
                    ts.reset();
                    int pos = -1;
                    while (ts.incrementToken()) {
                        pos += posInc.getPositionIncrement();
                        pb.add(new Term("body", term.toString()), pos);
                        n++;
                    }
                    ts.end();
                }
                if (n > 0) {
                    b.add(pb.build(), BooleanClause.Occur.MUST);
                }
            } else {
                loose.append(c);
                i++;
            }
        }
        java.util.LinkedHashSet<String> terms = new java.util.LinkedHashSet<>();
        try (TokenStream ts = analyzer.tokenStream("body", loose.toString())) {
            CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) {
                terms.add(term.toString());
            }
            ts.end();
        }
        for (String t : terms) {
            b.add(new TermQuery(new Term("body", t)), and ? BooleanClause.Occur.MUST : BooleanClause.Occur.SHOULD);
        }
        return b.build();
    }

    /** Top k page ids for a query. */
    public List<Long> search(Query q, int k) throws IOException {
        TopDocs td = searcher.search(q, k);
        List<Long> ids = new ArrayList<>();
        var stored = searcher.storedFields();
        for (ScoreDoc sd : td.scoreDocs) {
            ids.add(stored.document(sd.doc).getField("id").numericValue().longValue());
        }
        return ids;
    }

    /** Top k ScoreDocs only (no stored-field fetch): what the latency benchmark times. */
    public TopDocs searchRaw(Query q, int k) throws IOException {
        return searcher.search(q, k);
    }

    public int numDocs() {
        return reader.numDocs();
    }

    @Override
    public void close() throws IOException {
        reader.close();
        dir.close();
    }
}
