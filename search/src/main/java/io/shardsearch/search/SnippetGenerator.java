package io.shardsearch.search;

import io.shardsearch.analysis.Analyzer;
import io.shardsearch.analysis.Token;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Builds a short query-biased snippet: slides a window of {@code windowTokens} tokens across the
 * document and keeps the one covering the most distinct query terms (ties: more total hits,
 * then earlier). Matched words are wrapped in {@code <b>..</b>}; all other text is HTML-escaped.
 * O(T) per document for T tokens.
 */
public final class SnippetGenerator {

    private final Analyzer analyzer;
    private final int windowTokens;
    private final int maxChars;

    public SnippetGenerator(Analyzer analyzer) {
        this(analyzer, 30, 300);
    }

    public SnippetGenerator(Analyzer analyzer, int windowTokens, int maxChars) {
        this.analyzer = analyzer;
        this.windowTokens = windowTokens;
        this.maxChars = maxChars;
    }

    public String snippet(String text, List<String> queryTerms) {
        Set<String> qs = new HashSet<>(queryTerms);
        List<Token> tokens = analyzer.tokens(text);
        if (tokens.isEmpty() || qs.isEmpty()) {
            return escape(truncate(text, 0));
        }
        // sliding window over token indexes; count distinct matched terms with a small multiset
        java.util.HashMap<String, Integer> inWindow = new java.util.HashMap<>();
        int bestStart = 0;
        int bestDistinct = -1;
        int bestHits = -1;
        int hits = 0;
        int lo = 0;
        for (int hi = 0; hi < tokens.size(); hi++) {
            String t = tokens.get(hi).term();
            if (qs.contains(t)) {
                inWindow.merge(t, 1, Integer::sum);
                hits++;
            }
            while (tokens.get(hi).position() - tokens.get(lo).position() >= windowTokens) {
                String o = tokens.get(lo).term();
                if (qs.contains(o)) {
                    hits--;
                    if (inWindow.merge(o, -1, Integer::sum) == 0) {
                        inWindow.remove(o);
                    }
                }
                lo++;
            }
            if (inWindow.size() > bestDistinct || (inWindow.size() == bestDistinct && hits > bestHits)) {
                bestDistinct = inWindow.size();
                bestHits = hits;
                bestStart = lo;
            }
        }
        // expand window start a little to the left for context, clamp to a sentence-ish boundary
        int startTok = bestStart;
        int startChar = tokens.get(startTok).startOffset();
        if (bestDistinct > 0) {
            int back = Math.max(0, startTok - 3);
            startChar = tokens.get(back).startOffset();
        } else {
            startChar = 0;
        }
        // if the best window already fits in a snippet starting at the top, start at the top
        int windowEnd = tokens.get(Math.min(tokens.size() - 1, bestStart + windowTokens - 1)).endOffset();
        if (windowEnd <= maxChars) {
            startChar = 0;
        }
        int endChar = Math.min(text.length(), startChar + maxChars);
        // do not cut a word in half at the end
        int lastTokEnd = startChar;
        for (Token tk : tokens) {
            if (tk.startOffset() >= startChar && tk.endOffset() <= endChar) {
                lastTokEnd = tk.endOffset();
            }
        }
        endChar = Math.max(lastTokEnd, Math.min(endChar, startChar + 1));

        StringBuilder out = new StringBuilder(maxChars + 64);
        if (startChar > 0) {
            out.append("…");
        }
        int cursor = startChar;
        for (Token tk : tokens) {
            if (tk.startOffset() < startChar) {
                continue;
            }
            if (tk.endOffset() > endChar) {
                break;
            }
            if (qs.contains(tk.term())) {
                out.append(escape(text.substring(cursor, tk.startOffset())));
                out.append("<b>").append(escape(text.substring(tk.startOffset(), tk.endOffset()))).append("</b>");
                cursor = tk.endOffset();
            }
        }
        out.append(escape(text.substring(cursor, endChar)));
        if (endChar < text.length()) {
            out.append("…");
        }
        return out.toString().replace('\n', ' ');
    }

    private String truncate(String text, int from) {
        return text.substring(from, Math.min(text.length(), from + maxChars));
    }

    public static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '&' -> sb.append("&amp;");
                case '"' -> sb.append("&quot;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}
