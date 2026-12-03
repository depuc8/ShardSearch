package io.shardsearch.search;

import java.util.List;

/**
 * An analysed query.
 *
 * @param terms    distinct analysed terms in first-seen order; scores are summed in this order so
 *                 every evaluator (engine, oracle, every shard) produces bit-identical doubles
 * @param phrases  phrase constraints; each phrase term is also present in {@code terms}
 * @param operator how non-phrase terms combine
 */
public record Query(List<String> terms, List<Phrase> phrases, Operator operator) {

    /**
     * A phrase: terms with their positions relative to the first term. Stop words inside the
     * phrase leave gaps, e.g. "university of oxford" = [(univers,0),(oxford,2)].
     */
    public record Phrase(List<String> terms, int[] offsets) {
        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("\"");
            for (int i = 0; i < terms.size(); i++) {
                sb.append(i == 0 ? "" : " ").append(terms.get(i)).append('@').append(offsets[i]);
            }
            return sb.append('"').toString();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Phrase p && terms.equals(p.terms) && java.util.Arrays.equals(offsets, p.offsets);
        }

        @Override
        public int hashCode() {
            return terms.hashCode() * 31 + java.util.Arrays.hashCode(offsets);
        }
    }

    public boolean isEmpty() {
        return terms.isEmpty();
    }

    /** True if term {@code i} is a title-field term (scored as a boost, never required). */
    public boolean isTitleTerm(int i) {
        return io.shardsearch.index.MemoryIndex.isTitleTerm(terms.get(i));
    }

    /** True if term {@code i} must occur in every match. */
    public boolean isRequired(int i) {
        String t = terms.get(i);
        if (isTitleTerm(i)) {
            return false;
        }
        if (operator == Operator.AND) {
            return true;
        }
        for (Phrase p : phrases) {
            if (p.terms().contains(t)) {
                return true;
            }
        }
        return false;
    }

    /** Stable text form, used as the cache key at the broker. */
    public String canonical() {
        return operator + "|" + String.join(" ", terms) + "|" + phrases;
    }
}
