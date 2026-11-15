package io.shardsearch.broker;

import io.shardsearch.search.Operator;

/**
 * A client search request.
 *
 * @param query      raw user query
 * @param k          number of results
 * @param operator   AND or OR for keywords
 * @param snippets   compute snippets
 * @param exhaustive disable WAND (benchmarks)
 * @param useCache   allow serving from / storing in the broker's result cache
 */
public record SearchRequest(String query, int k, Operator operator, boolean snippets, boolean exhaustive, boolean useCache) {

    public static SearchRequest of(String query) {
        return new SearchRequest(query, 10, Operator.OR, true, false, true);
    }

    public SearchRequest withOperator(Operator op) {
        return new SearchRequest(query, k, op, snippets, exhaustive, useCache);
    }

    public SearchRequest withK(int newK) {
        return new SearchRequest(query, newK, operator, snippets, exhaustive, useCache);
    }

    public SearchRequest withCache(boolean c) {
        return new SearchRequest(query, k, operator, snippets, exhaustive, c);
    }

    public SearchRequest withSnippets(boolean s) {
        return new SearchRequest(query, k, operator, s, exhaustive, useCache);
    }

    public SearchRequest withExhaustive(boolean e) {
        return new SearchRequest(query, k, operator, snippets, e, useCache);
    }
}
