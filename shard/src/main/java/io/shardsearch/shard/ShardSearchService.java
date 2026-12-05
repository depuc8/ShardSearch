package io.shardsearch.shard;

import io.shardsearch.analysis.Analyzer;
import io.shardsearch.analysis.EnglishAnalyzer;
import io.shardsearch.index.Index;
import io.shardsearch.index.IndexDocument;
import io.shardsearch.proto.DocRef;
import io.shardsearch.proto.FetchRequest;
import io.shardsearch.proto.FetchResponse;
import io.shardsearch.proto.FetchedDoc;
import io.shardsearch.proto.HealthResponse;
import io.shardsearch.proto.Hit;
import io.shardsearch.proto.ShardSearchRequest;
import io.shardsearch.proto.ShardSearchResponse;
import io.shardsearch.proto.TermStatsRequest;
import io.shardsearch.proto.TermStatsResponse;
import io.shardsearch.search.Bm25Scorer;
import io.shardsearch.search.IndexSearcher;
import io.shardsearch.search.Query;
import io.shardsearch.search.ScoredDoc;
import io.shardsearch.search.Scorer;
import io.shardsearch.search.SnippetGenerator;
import io.shardsearch.search.TermStatistics;
import io.shardsearch.search.TopDocs;
import java.io.Closeable;

/**
 * One shard's query logic, independent of transport: the gRPC service and the in-process
 * client used for single-node mode and tests both call this.
 */
public final class ShardSearchService implements Closeable {

    private final Index index;
    private final IndexSearcher searcher;
    private final SnippetGenerator snippets;
    private final io.shardsearch.search.TitleSuggester suggester;
    private final int shardId;
    private final int numShards;
    private final String replicaId;

    public ShardSearchService(Index index, String replicaId) {
        this(index, replicaId, new Bm25Scorer(), new EnglishAnalyzer());
    }

    public ShardSearchService(Index index, String replicaId, Scorer scorer, Analyzer analyzer) {
        if (!analyzer.id().equals(index.manifest().analyzerId())) {
            throw new IllegalArgumentException("index built with analyzer " + index.manifest().analyzerId()
                    + " but serving with " + analyzer.id());
        }
        this.index = index;
        this.searcher = new IndexSearcher(index.segments(), scorer);
        this.snippets = new SnippetGenerator(analyzer);
        this.suggester = new io.shardsearch.search.TitleSuggester(index.segments(), analyzer);
        this.shardId = index.manifest().shard();
        this.numShards = index.manifest().shards();
        this.replicaId = replicaId;
    }

    public int shardId() {
        return shardId;
    }

    public String replicaId() {
        return replicaId;
    }

    public long docCount() {
        return index.docCount();
    }

    public ShardSearchResponse search(ShardSearchRequest req) {
        long t0 = System.nanoTime();
        Query q = ProtoConvert.fromProto(req.getQuery());
        TermStatistics stats = req.hasStats() ? ProtoConvert.fromProto(req.getStats()) : searcher.localStatistics();
        int k = Math.max(1, Math.min(req.getK() == 0 ? 10 : req.getK(), 1000));
        TopDocs td = searcher.search(q, k, stats, req.getExhaustive() ? IndexSearcher.Mode.EXHAUSTIVE : IndexSearcher.Mode.WAND);
        ShardSearchResponse.Builder out = ShardSearchResponse.newBuilder()
                .setShardId(shardId)
                .setReplicaId(replicaId)
                .setMatched(td.matched());
        for (ScoredDoc h : td.hits()) {
            Hit.Builder hb = Hit.newBuilder().setGlobalId(h.globalId()).setScore(h.score())
                    .setSegment(h.segment()).setDoc(h.doc());
            if (req.getIdsOnly()) {
                out.addHits(hb);
                continue;
            }
            IndexDocument d = searcher.document(h);
            hb.setTitle(d.title());
            if (req.getWithSnippets()) {
                hb.setSnippet(snippets.snippet(d.text(), q.terms()));
            }
            out.addHits(hb);
        }
        return out.setTookMicros((System.nanoTime() - t0) / 1000).build();
    }

    public io.shardsearch.proto.SuggestResponse suggest(io.shardsearch.proto.SuggestRequest req) {
        var out = io.shardsearch.proto.SuggestResponse.newBuilder();
        int k = Math.max(1, Math.min(req.getK() == 0 ? 8 : req.getK(), 50));
        for (var s : suggester.suggest(req.getPrefix(), k)) {
            out.addSuggestions(io.shardsearch.proto.Suggestion.newBuilder()
                    .setGlobalId(s.globalId()).setTitle(s.title()).setWeight(s.weight()));
        }
        return out.build();
    }

    /** Phase 2: stored fields and snippets for documents chosen by the broker. */
    public FetchResponse fetch(FetchRequest req) {
        FetchResponse.Builder out = FetchResponse.newBuilder().setShardId(shardId);
        for (DocRef ref : req.getDocsList()) {
            if (ref.getSegment() < 0 || ref.getSegment() >= index.segments().size()
                    || ref.getDoc() < 0 || ref.getDoc() >= index.segments().get(ref.getSegment()).docCount()) {
                throw new IllegalArgumentException("bad doc handle " + ref);
            }
            ScoredDoc h = new ScoredDoc(ref.getGlobalId(), 0, ref.getSegment(), ref.getDoc());
            IndexDocument d = searcher.document(h);
            if (d.globalId() != ref.getGlobalId()) {
                throw new IllegalArgumentException("handle " + ref + " points at doc " + d.globalId()
                        + " (replica serves different segments)");
            }
            FetchedDoc.Builder fb = FetchedDoc.newBuilder().setGlobalId(d.globalId()).setTitle(d.title());
            if (req.getWithSnippets()) {
                fb.setSnippet(snippets.snippet(d.text(), req.getTermsList()));
            }
            out.addDocs(fb);
        }
        return out.build();
    }

    public TermStatsResponse termStats(TermStatsRequest req) {
        TermStatsResponse.Builder b = TermStatsResponse.newBuilder()
                .setShardId(shardId)
                .setDocCount(searcher.localStatistics().collection().docCount())
                .setTotalTokens(searcher.localStatistics().collection().totalTokens());
        for (String t : req.getTermsList()) {
            b.putDocFreqs(t, searcher.localStatistics().docFreq(t));
        }
        return b.build();
    }

    public HealthResponse health() {
        return HealthResponse.newBuilder()
                .setShardId(shardId)
                .setNumShards(numShards)
                .setReplicaId(replicaId)
                .setDocCount(index.docCount())
                .setSegments(index.segments().size())
                .setServing(true)
                .build();
    }

    @Override
    public void close() {
        index.close();
    }
}
