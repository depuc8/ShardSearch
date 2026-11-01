package io.shardsearch.analysis;

import java.text.Normalizer;
import java.util.Set;

/**
 * The default pipeline: tokenize on letter/digit runs, fold accents, lowercase, strip English
 * possessives, drop stop words, Porter-stem.
 *
 * <p>Thread-safe: per-call state lives on the stack and the stemmer is thread-local.
 */
public final class EnglishAnalyzer implements Analyzer {

    /** Tokens longer than this are dropped (base64 blobs, long URLs, table junk). */
    public static final int MAX_TOKEN_LENGTH = 40;

    private static final ThreadLocal<PorterStemmer> STEMMER = ThreadLocal.withInitial(PorterStemmer::new);

    private final Set<String> stopWords;
    private final boolean stem;

    public EnglishAnalyzer() {
        this(StopWords.ENGLISH, true);
    }

    public EnglishAnalyzer(Set<String> stopWords, boolean stem) {
        this.stopWords = stopWords;
        this.stem = stem;
    }

    @Override
    public String id() {
        return "english-v1" + (stem ? "" : "-nostem") + (stopWords.isEmpty() ? "-nostop" : "");
    }

    @Override
    public void analyze(CharSequence text, TokenSink sink) {
        final int n = text.length();
        final StringBuilder buf = new StringBuilder(32);
        int position = 0;
        int i = 0;
        while (i < n) {
            // skip separators
            while (i < n && !isWordChar(text.charAt(i))) {
                i++;
            }
            if (i >= n) {
                break;
            }
            int start = i;
            buf.setLength(0);
            boolean nonAscii = false;
            while (i < n) {
                char c = text.charAt(i);
                if (isWordChar(c)) {
                    nonAscii |= c > 127;
                    buf.append(c);
                    i++;
                } else if (isApostrophe(c) && i + 1 < n && isWordChar(text.charAt(i + 1)) && buf.length() > 0) {
                    // keep intra-word apostrophes (don't, o'neil, john's) as part of the token
                    buf.append('\'');
                    i++;
                } else {
                    break;
                }
            }
            int end = i;
            String term = normalize(buf, nonAscii);
            if (term == null) {
                continue; // dropped tokens do not consume a position (junk, not words)
            }
            int pos = position++;
            if (stopWords.contains(term)) {
                continue; // stop words consume a position so phrase gaps stay consistent
            }
            if (stem) {
                term = STEMMER.get().stem(term);
            }
            sink.accept(term, pos, start, end);
        }
    }

    private String normalize(StringBuilder buf, boolean nonAscii) {
        String s = buf.toString();
        if (nonAscii) {
            s = foldAccents(s);
        }
        s = s.toLowerCase(java.util.Locale.ROOT);
        // possessive: john's -> john
        if (s.endsWith("'s")) {
            s = s.substring(0, s.length() - 2);
        }
        if (s.indexOf('\'') >= 0) {
            s = s.replace("'", "");
        }
        if (s.isEmpty() || s.length() > MAX_TOKEN_LENGTH) {
            return null;
        }
        return s;
    }

    static String foldAccents(String s) {
        String d = Normalizer.normalize(s, Normalizer.Form.NFD);
        StringBuilder out = new StringBuilder(d.length());
        for (int i = 0; i < d.length(); i++) {
            char c = d.charAt(i);
            if (Character.getType(c) != Character.NON_SPACING_MARK) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isWordChar(char c) {
        if (c < 128) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
        }
        return Character.isLetterOrDigit(c);
    }

    private static boolean isApostrophe(char c) {
        return c == '\'' || c == '’';
    }
}
