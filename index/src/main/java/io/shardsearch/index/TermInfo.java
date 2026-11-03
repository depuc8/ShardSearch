package io.shardsearch.index;

/**
 * Per-term statistics stored in the term dictionary.
 *
 * @param docFreq      number of documents containing the term
 * @param totalTermFreq total occurrences across all documents
 * @param maxTf        largest term frequency in any one document (for score upper bounds)
 * @param minDocLen    shortest document containing the term (for score upper bounds)
 * @param docsOffset   byte offset of the term's doc/freq stream in the postings file
 * @param posOffset    byte offset of the term's position stream in the positions file
 * @param skipOffset   byte offset of the term's skip entries, or -1 if the list is too short
 */
public record TermInfo(int docFreq, long totalTermFreq, int maxTf, int minDocLen,
                       long docsOffset, long posOffset, long skipOffset) {
}
