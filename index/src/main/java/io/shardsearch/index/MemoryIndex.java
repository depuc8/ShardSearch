package io.shardsearch.index;

import io.shardsearch.analysis.Analyzer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * The in-memory write buffer: documents are analysed and appended here, then the whole buffer
 * is flushed as one immutable on-disk segment. It is also a complete {@link SegmentReader}, so a
 * small index can be searched without touching disk.
 *
 * <p>Not thread-safe for writes; each indexing thread owns its own buffer.
 */
public final class MemoryIndex implements SegmentReader {

    /**
     * Prefix of title-field terms. Analyzer output never contains ':', so "t:paris" (the title
     * field) can never collide with a body term.
     */
    public static final String TITLE_PREFIX = "t:";

    /**
     * Prefix of the whole-title term: the analysed title as one term ("T:solar system"), so a
     * query that is exactly an article's title can be boosted (navigational queries).
     */
    public static final String EXACT_TITLE_PREFIX = "T:";

    /** True for title-field terms of either kind. */
    public static boolean isTitleTerm(String term) {
        return term.length() > 1 && term.charAt(1) == ':' && (term.charAt(0) == 't' || term.charAt(0) == 'T');
    }

    /** Postings for one term, kept as parallel primitive arrays. */
    static final class TermBuffer {
        final IntList docs = new IntList(2);
        final IntList freqs = new IntList(2);
        final IntList positions = new IntList(4);
        int maxTf;
        int minDocLen = Integer.MAX_VALUE;
        long totalTf;

        long bytes() {
            return 64 + docs.bytes() + freqs.bytes() + positions.bytes();
        }
    }

    private final Analyzer analyzer;
    private final String name;
    private final HashMap<String, TermBuffer> terms = new HashMap<>();
    private final IntList docLengths = new IntList(1024);
    private final List<IndexDocument> stored = new ArrayList<>();
    private long totalTokens;
    private long estimatedBytes;
    private String[] sortedTerms; // built lazily for reads; invalidated by writes

    public MemoryIndex(Analyzer analyzer) {
        this(analyzer, "mem");
    }

    public MemoryIndex(Analyzer analyzer, String name) {
        this.analyzer = analyzer;
        this.name = name;
    }

    /** Analyses and buffers one document; returns its local docID. */
    public int add(IndexDocument doc) {
        int docId = stored.size();
        // group positions per term for this document
        Map<String, IntList> perDoc = new HashMap<>();
        int[] length = {0};
        analyzer.analyze(doc.indexedText(), (term, pos, s, e) -> {
            perDoc.computeIfAbsent(term, k -> new IntList(2)).add(pos);
            length[0]++;
        });
        int dl = length[0];
        // title field: each title term again under TITLE_PREFIX, for title boosting. These do not
        // count towards the document length (the title is already part of the body text).
        StringBuilder exact = new StringBuilder();
        analyzer.analyze(doc.title(), (term, pos, s, e) -> {
            perDoc.computeIfAbsent(TITLE_PREFIX + term, k -> new IntList(1)).add(pos);
            exact.append(exact.isEmpty() ? "" : " ").append(term);
        });
        if (!exact.isEmpty()) {
            perDoc.computeIfAbsent(EXACT_TITLE_PREFIX + exact, k -> new IntList(1)).add(0);
        }
        for (Map.Entry<String, IntList> en : perDoc.entrySet()) {
            TermBuffer tb = terms.get(en.getKey());
            if (tb == null) {
                tb = new TermBuffer();
                terms.put(en.getKey(), tb);
                estimatedBytes += 64 + 2L * en.getKey().length();
            }
            IntList ps = en.getValue();
            long before = tb.bytes();
            tb.docs.add(docId);
            tb.freqs.add(ps.size);
            for (int i = 0; i < ps.size; i++) {
                tb.positions.add(ps.a[i]);
            }
            tb.maxTf = Math.max(tb.maxTf, ps.size);
            tb.minDocLen = Math.min(tb.minDocLen, dl);
            tb.totalTf += ps.size;
            estimatedBytes += tb.bytes() - before;
        }
        docLengths.add(dl);
        stored.add(doc);
        totalTokens += dl;
        estimatedBytes += 48 + 2L * (doc.title().length() + doc.text().length());
        sortedTerms = null;
        return docId;
    }

    /** Rough heap footprint, used to decide when to flush. */
    public long estimatedBytes() {
        return estimatedBytes;
    }

    public boolean isEmpty() {
        return stored.isEmpty();
    }

    TermBuffer termBuffer(String term) {
        return terms.get(term);
    }

    String[] sortedTerms() {
        if (sortedTerms == null) {
            String[] t = terms.keySet().toArray(new String[0]);
            Arrays.sort(t);
            sortedTerms = t;
        }
        return sortedTerms;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public int docCount() {
        return stored.size();
    }

    @Override
    public long totalTokens() {
        return totalTokens;
    }

    @Override
    public int termCount() {
        return terms.size();
    }

    @Override
    public TermInfo termInfo(String term) {
        TermBuffer tb = terms.get(term);
        if (tb == null) {
            return null;
        }
        return new TermInfo(tb.docs.size, tb.totalTf, tb.maxTf, tb.minDocLen, -1, -1, -1);
    }

    @Override
    public PostingsEnum postings(String term, TermInfo info, boolean withPositions) {
        TermBuffer tb = terms.get(term);
        return tb == null ? EmptyPostings.INSTANCE : new BufferPostings(tb);
    }

    /** Iterates a {@link TermBuffer}. */
    private final class BufferPostings implements PostingsEnum {
        private final int[] docs;
        private final int[] freqs;
        private final int[] positions;
        private final int n;
        private int i = -1;
        private int posBase;   // index into positions of the current doc's first position
        private int posRead;
        private int doc = -1;
        BufferPostings(TermBuffer tb) {
            this.docs = tb.docs.a;
            this.freqs = tb.freqs.a;
            this.positions = tb.positions.a;
            this.n = tb.docs.size;
        }

        @Override
        public int docID() {
            return doc;
        }

        @Override
        public int nextDoc() {
            if (i >= 0 && i < n) {
                posBase += freqs[i];
            }
            i++;
            posRead = 0;
            return doc = i < n ? docs[i] : NO_MORE_DOCS;
        }

        @Override
        public int advance(int target) {
            int d;
            do {
                d = nextDoc();
            } while (d < target);
            return d;
        }

        @Override
        public int freq() {
            return freqs[i];
        }

        @Override
        public int nextPosition() {
            return positions[posBase + posRead++];
        }

        @Override
        public int cost() {
            return n;
        }

        // one block covering the whole list
        @Override
        public int advanceShallow(int target) {
            return n == 0 || target > docs[n - 1] ? NO_MORE_DOCS : docs[n - 1];
        }

        @Override
        public double blockMaxScore(ImpactScorer scorer) {
            return maxScore(scorer);
        }

        /** Exact: a scan of the whole list (the in-memory index is small). */
        @Override
        public double maxScore(ImpactScorer scorer) {
            double max = 0;
            for (int j = 0; j < n; j++) {
                max = Math.max(max, scorer.score(freqs[j], docLengths.get(docs[j])));
            }
            return max;
        }
    }

    @Override
    public Iterator<String> terms() {
        return Arrays.asList(sortedTerms()).iterator();
    }

    @Override
    public int docLength(int doc) {
        return docLengths.get(doc);
    }

    @Override
    public long globalId(int doc) {
        return stored.get(doc).globalId();
    }

    @Override
    public IndexDocument document(int doc) {
        return stored.get(doc);
    }

    @Override
    public String analyzerId() {
        return analyzer.id();
    }

    public Analyzer analyzer() {
        return analyzer;
    }
}
