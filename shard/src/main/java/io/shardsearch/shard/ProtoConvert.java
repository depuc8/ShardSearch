package io.shardsearch.shard;

import io.shardsearch.proto.AnalyzedQuery;
import io.shardsearch.proto.GlobalStats;
import io.shardsearch.proto.Phrase;
import io.shardsearch.search.CollectionStats;
import io.shardsearch.search.FixedStatistics;
import io.shardsearch.search.Operator;
import io.shardsearch.search.Query;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Converts between search-module types and their protobuf wire forms. */
public final class ProtoConvert {

    private ProtoConvert() {
    }

    public static AnalyzedQuery toProto(Query q) {
        AnalyzedQuery.Builder b = AnalyzedQuery.newBuilder()
                .addAllTerms(q.terms())
                .setOp(q.operator() == Operator.AND ? io.shardsearch.proto.Operator.AND : io.shardsearch.proto.Operator.OR);
        for (Query.Phrase p : q.phrases()) {
            Phrase.Builder pb = Phrase.newBuilder().addAllTerms(p.terms());
            for (int o : p.offsets()) {
                pb.addOffsets(o);
            }
            b.addPhrases(pb);
        }
        return b.build();
    }

    public static Query fromProto(AnalyzedQuery a) {
        List<Query.Phrase> phrases = new ArrayList<>();
        for (Phrase p : a.getPhrasesList()) {
            int[] offs = new int[p.getOffsetsCount()];
            for (int i = 0; i < offs.length; i++) {
                offs[i] = p.getOffsets(i);
            }
            phrases.add(new Query.Phrase(List.copyOf(p.getTermsList()), offs));
        }
        return new Query(List.copyOf(a.getTermsList()), List.copyOf(phrases),
                a.getOp() == io.shardsearch.proto.Operator.AND ? Operator.AND : Operator.OR);
    }

    public static GlobalStats toProto(FixedStatistics s) {
        return GlobalStats.newBuilder()
                .setDocCount(s.collection().docCount())
                .setTotalTokens(s.collection().totalTokens())
                .putAllDocFreqs(s.docFreqs())
                .build();
    }

    public static FixedStatistics fromProto(GlobalStats g) {
        return new FixedStatistics(new CollectionStats(g.getDocCount(), g.getTotalTokens()), Map.copyOf(g.getDocFreqsMap()));
    }
}
