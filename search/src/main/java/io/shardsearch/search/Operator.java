package io.shardsearch.search;

/** How plain keywords combine. Phrases are always required. */
public enum Operator {
    /** every keyword must match */
    AND,
    /** any keyword may match; more matches score higher */
    OR;

    public static Operator parse(String s) {
        return s == null || s.isBlank() ? OR : Operator.valueOf(s.trim().toUpperCase(java.util.Locale.ROOT));
    }
}
