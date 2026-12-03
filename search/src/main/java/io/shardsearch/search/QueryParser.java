package io.shardsearch.search;

import io.shardsearch.analysis.Analyzer;
import io.shardsearch.analysis.Token;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Parses user input into a {@link Query} using the same analyzer as indexing.
 *
 * <p>Syntax: free keywords, plus {@code "quoted phrases"}. The operator for keywords comes from
 * the caller, or from a bare {@code AND} / {@code OR} written between words (upper case only, so
 * the lowercase words "and"/"or" still work as ordinary (stop) words).
 */
public final class QueryParser {

    private final Analyzer analyzer;

    public QueryParser(Analyzer analyzer) {
        this.analyzer = analyzer;
    }

    public Query parse(String input, Operator defaultOperator) {
        return parse(input, defaultOperator, false);
    }

    /**
     * @param titleBoost also add an optional title-field clause for every keyword, so documents
     *                   whose title contains the query words rank higher
     */
    public Query parse(String input, Operator defaultOperator, boolean titleBoost) {
        Operator op = defaultOperator;
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        List<Query.Phrase> phrases = new ArrayList<>();
        StringBuilder loose = new StringBuilder();

        int i = 0;
        int n = input.length();
        while (i < n) {
            char c = input.charAt(i);
            if (c == '"') {
                int close = input.indexOf('"', i + 1);
                String phraseText = close < 0 ? input.substring(i + 1) : input.substring(i + 1, close);
                i = close < 0 ? n : close + 1;
                List<Token> toks = analyzer.tokens(phraseText);
                if (toks.size() == 1) {
                    terms.add(toks.get(0).term());
                } else if (toks.size() > 1) {
                    List<String> pt = new ArrayList<>(toks.size());
                    int[] offs = new int[toks.size()];
                    int base = toks.get(0).position();
                    for (int k = 0; k < toks.size(); k++) {
                        pt.add(toks.get(k).term());
                        offs[k] = toks.get(k).position() - base;
                        terms.add(toks.get(k).term());
                    }
                    phrases.add(new Query.Phrase(List.copyOf(pt), offs));
                }
            } else {
                loose.append(c);
                i++;
            }
        }
        StringBuilder rest = new StringBuilder();
        for (String w : loose.toString().split("\\s+")) {
            if (w.equals("AND")) {
                op = Operator.AND;
            } else if (w.equals("OR")) {
                op = Operator.OR;
            } else {
                rest.append(w).append(' ');
            }
        }
        terms.addAll(analyzer.terms(rest));
        if (titleBoost && !terms.isEmpty()) {
            List<String> body = List.copyOf(terms);
            for (String t : body) {
                terms.add(io.shardsearch.index.MemoryIndex.TITLE_PREFIX + t);
            }
            terms.add(io.shardsearch.index.MemoryIndex.EXACT_TITLE_PREFIX + String.join(" ", body));
        }
        return new Query(List.copyOf(terms), List.copyOf(phrases), op);
    }
}
