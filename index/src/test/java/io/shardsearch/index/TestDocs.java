package io.shardsearch.index;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

final class TestDocs {
    private TestDocs() {
    }

    static List<IndexDocument> random(long seed, int n, int vocab, int maxLen) {
        Random rnd = new Random(seed);
        List<IndexDocument> out = new ArrayList<>();
        for (int d = 0; d < n; d++) {
            StringBuilder sb = new StringBuilder();
            int len = 1 + rnd.nextInt(maxLen);
            for (int i = 0; i < len; i++) {
                // skewed distribution so a few terms get long postings lists (skip data)
                int w = (int) Math.floor(Math.pow(rnd.nextDouble(), 3) * vocab);
                sb.append("w").append(Integer.toString(w, 36)).append("x ");
            }
            out.add(new IndexDocument(d * 10L + 1, "T" + d, sb.toString()));
        }
        return out;
    }
}
