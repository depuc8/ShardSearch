package io.shardsearch.search;

import io.shardsearch.index.IndexDocument;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Generates a reproducible synthetic corpus with a Zipf-like word distribution, plus queries. */
final class RandomCorpus {

    final List<String> vocabulary = new ArrayList<>();
    final List<IndexDocument> docs = new ArrayList<>();
    private final double[] cdf;
    private final Random rnd;

    RandomCorpus(long seed, int vocabSize, int docCount, int maxDocLen) {
        rnd = new Random(seed);
        for (int i = 0; i < vocabSize; i++) {
            vocabulary.add(word(i));
        }
        // a few stop words mixed in so positions have gaps
        vocabulary.set(3, "the");
        vocabulary.set(7, "of");
        cdf = new double[vocabSize];
        double sum = 0;
        for (int i = 0; i < vocabSize; i++) {
            sum += 1.0 / (i + 1);
            cdf[i] = sum;
        }
        for (int i = 0; i < vocabSize; i++) {
            cdf[i] /= sum;
        }
        for (int d = 0; d < docCount; d++) {
            int len = 1 + rnd.nextInt(maxDocLen);
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < len; j++) {
                sb.append(sample()).append(j % 11 == 10 ? ". " : " ");
            }
            // global ids are sparse and shuffled-ish so they differ from local docIDs
            long gid = (long) d * 7 + 3;
            docs.add(new IndexDocument(gid, "Title " + sample(), sb.toString().trim()));
        }
    }

    private static String word(int i) {
        // pronounceable, stemming-stable-ish words: consonant-vowel syllables
        String c = "bdfgklmnprstvz";
        String v = "aeiou";
        StringBuilder sb = new StringBuilder();
        int x = i + 1;
        do {
            sb.append(c.charAt(x % c.length()));
            x /= c.length();
            sb.append(v.charAt(x % v.length()));
            x /= v.length();
        } while (x > 0);
        return sb.toString();
    }

    String sample() {
        double u = rnd.nextDouble();
        int lo = 0;
        int hi = cdf.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (cdf[mid] < u) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return vocabulary.get(lo);
    }

    /** A random query string: keywords, sometimes a phrase lifted from a real document. */
    String randomQuery() {
        StringBuilder q = new StringBuilder();
        int n = 1 + rnd.nextInt(4);
        for (int i = 0; i < n; i++) {
            q.append(rnd.nextInt(4) == 0 ? vocabulary.get(rnd.nextInt(vocabulary.size())) : sample()).append(' ');
        }
        if (rnd.nextInt(4) == 0) {
            String[] words = docs.get(rnd.nextInt(docs.size())).text().split("[ .]+");
            int start = rnd.nextInt(words.length);
            int len = Math.min(words.length - start, 2 + rnd.nextInt(2));
            q.append('"');
            for (int i = 0; i < len; i++) {
                q.append(words[start + i]).append(' ');
            }
            q.append('"');
        }
        return q.toString();
    }

    Operator randomOperator() {
        return rnd.nextBoolean() ? Operator.AND : Operator.OR;
    }
}
