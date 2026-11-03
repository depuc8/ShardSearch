package io.shardsearch.search;

import java.util.List;

/**
 * Result of one search.
 *
 * @param hits           best-first top k
 * @param matched        documents that matched the query and were fully scored; with WAND this
 *                       is a lower bound on the true match count (skipped documents are not seen)
 * @param postingsScored postings entries scored (a cost measure for comparing evaluators)
 */
public record TopDocs(List<ScoredDoc> hits, long matched, long postingsScored) {
}
