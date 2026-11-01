package io.shardsearch.analysis;

/**
 * The Porter stemming algorithm (M.F. Porter, "An algorithm for suffix stripping", 1980).
 *
 * <p>Follows Martin Porter's public-domain reference implementation step by step, including the
 * two departures from the published paper that the reference code makes (and that Lucene's
 * PorterStemFilter shares): step 1c accepts any vowel in the stem, and "logi" maps to "log".
 *
 * <p>Instances are not thread-safe; they reuse a char buffer. Create one per thread.
 */
public final class PorterStemmer {

    private char[] b = new char[64];
    private int k;   // end of current word (inclusive)
    private int j;   // general offset into the word
    private int k0;  // start of word (always 0 here)

    /** Returns the stem of a lowercase ASCII word. Words of length &lt;= 2 are returned unchanged. */
    public String stem(String word) {
        int len = word.length();
        if (len <= 2) {
            return word;
        }
        if (b.length < len) {
            b = new char[len + 16];
        }
        for (int i = 0; i < len; i++) {
            char c = word.charAt(i);
            if (c < 'a' || c > 'z') {
                return word; // only stem plain lowercase ASCII words
            }
            b[i] = c;
        }
        k0 = 0;
        k = len - 1;
        step1ab();
        if (k > k0) {
            step1c();
            step2();
            step3();
            step4();
            step5();
        }
        // Length alone does not tell us whether the word changed (step 1c rewrites y -> i in place).
        if (k + 1 == len && word.contentEquals(java.nio.CharBuffer.wrap(b, 0, len))) {
            return word;
        }
        return new String(b, 0, k + 1);
    }

    /** True if b[i] is a consonant. */
    private boolean cons(int i) {
        switch (b[i]) {
            case 'a', 'e', 'i', 'o', 'u':
                return false;
            case 'y':
                return i == k0 || !cons(i - 1);
            default:
                return true;
        }
    }

    /**
     * Measures the number of consonant sequences between k0 and j. With c a consonant sequence
     * and v a vowel sequence, and [..] meaning optional: [c](vc)^m[v] gives m.
     */
    private int m() {
        int n = 0;
        int i = k0;
        while (true) {
            if (i > j) {
                return n;
            }
            if (!cons(i)) {
                break;
            }
            i++;
        }
        i++;
        while (true) {
            while (true) {
                if (i > j) {
                    return n;
                }
                if (cons(i)) {
                    break;
                }
                i++;
            }
            i++;
            n++;
            while (true) {
                if (i > j) {
                    return n;
                }
                if (!cons(i)) {
                    break;
                }
                i++;
            }
            i++;
        }
    }

    /** True if k0..j contains a vowel. */
    private boolean vowelInStem() {
        for (int i = k0; i <= j; i++) {
            if (!cons(i)) {
                return true;
            }
        }
        return false;
    }

    /** True if j, j-1 is a double consonant. */
    private boolean doublec(int jj) {
        if (jj < k0 + 1) {
            return false;
        }
        if (b[jj] != b[jj - 1]) {
            return false;
        }
        return cons(jj);
    }

    /**
     * True if i-2,i-1,i is consonant-vowel-consonant and the last consonant is not w, x or y.
     * Used to restore an e at the end of a short word (cav(e), lov(e), hop(e)).
     */
    private boolean cvc(int i) {
        if (i < k0 + 2 || !cons(i) || cons(i - 1) || !cons(i - 2)) {
            return false;
        }
        char ch = b[i];
        return ch != 'w' && ch != 'x' && ch != 'y';
    }

    private boolean ends(String s) {
        int l = s.length();
        int o = k - l + 1;
        if (o < k0) {
            return false;
        }
        for (int i = 0; i < l; i++) {
            if (b[o + i] != s.charAt(i)) {
                return false;
            }
        }
        j = k - l;
        return true;
    }

    /** Sets j+1..k to s, readjusting k. */
    private void setto(String s) {
        int l = s.length();
        int o = j + 1;
        for (int i = 0; i < l; i++) {
            b[o + i] = s.charAt(i);
        }
        k = j + l;
    }

    private void r(String s) {
        if (m() > 0) {
            setto(s);
        }
    }

    /** Removes plurals and -ed or -ing. */
    private void step1ab() {
        if (b[k] == 's') {
            if (ends("sses")) {
                k -= 2;
            } else if (ends("ies")) {
                setto("i");
            } else if (b[k - 1] != 's') {
                k--;
            }
        }
        if (ends("eed")) {
            if (m() > 0) {
                k--;
            }
        } else if ((ends("ed") || ends("ing")) && vowelInStem()) {
            k = j;
            if (ends("at")) {
                setto("ate");
            } else if (ends("bl")) {
                setto("ble");
            } else if (ends("iz")) {
                setto("ize");
            } else if (doublec(k)) {
                k--;
                char ch = b[k];
                if (ch == 'l' || ch == 's' || ch == 'z') {
                    k++;
                }
            } else if (m() == 1 && cvc(k)) {
                setto("e");
            }
        }
    }

    /** Turns terminal y to i when there is another vowel in the stem. */
    private void step1c() {
        if (ends("y") && vowelInStem()) {
            b[k] = 'i';
        }
    }

    /** Maps double suffixes to single ones, e.g. -ization -> -ize. */
    private void step2() {
        if (k == k0) {
            return;
        }
        switch (b[k - 1]) {
            case 'a':
                if (ends("ational")) { r("ate"); break; }
                if (ends("tional")) { r("tion"); break; }
                break;
            case 'c':
                if (ends("enci")) { r("ence"); break; }
                if (ends("anci")) { r("ance"); break; }
                break;
            case 'e':
                if (ends("izer")) { r("ize"); break; }
                break;
            case 'l':
                if (ends("bli")) { r("ble"); break; }
                if (ends("alli")) { r("al"); break; }
                if (ends("entli")) { r("ent"); break; }
                if (ends("eli")) { r("e"); break; }
                if (ends("ousli")) { r("ous"); break; }
                break;
            case 'o':
                if (ends("ization")) { r("ize"); break; }
                if (ends("ation")) { r("ate"); break; }
                if (ends("ator")) { r("ate"); break; }
                break;
            case 's':
                if (ends("alism")) { r("al"); break; }
                if (ends("iveness")) { r("ive"); break; }
                if (ends("fulness")) { r("ful"); break; }
                if (ends("ousness")) { r("ous"); break; }
                break;
            case 't':
                if (ends("aliti")) { r("al"); break; }
                if (ends("iviti")) { r("ive"); break; }
                if (ends("biliti")) { r("ble"); break; }
                break;
            case 'g':
                if (ends("logi")) { r("log"); break; }
                break;
            default:
                break;
        }
    }

    /** Deals with -ic-, -full, -ness etc. */
    private void step3() {
        switch (b[k]) {
            case 'e':
                if (ends("icate")) { r("ic"); break; }
                if (ends("ative")) { r(""); break; }
                if (ends("alize")) { r("al"); break; }
                break;
            case 'i':
                if (ends("iciti")) { r("ic"); break; }
                break;
            case 'l':
                if (ends("ical")) { r("ic"); break; }
                if (ends("ful")) { r(""); break; }
                break;
            case 's':
                if (ends("ness")) { r(""); break; }
                break;
            default:
                break;
        }
    }

    /** Takes off -ant, -ence etc. in context &lt;c&gt;vcvc&lt;v&gt;. */
    private void step4() {
        if (k == k0) {
            return;
        }
        switch (b[k - 1]) {
            case 'a':
                if (ends("al")) break;
                return;
            case 'c':
                if (ends("ance")) break;
                if (ends("ence")) break;
                return;
            case 'e':
                if (ends("er")) break;
                return;
            case 'i':
                if (ends("ic")) break;
                return;
            case 'l':
                if (ends("able")) break;
                if (ends("ible")) break;
                return;
            case 'n':
                if (ends("ant")) break;
                if (ends("ement")) break;
                if (ends("ment")) break;
                if (ends("ent")) break;
                return;
            case 'o':
                if (ends("ion") && j >= k0 && (b[j] == 's' || b[j] == 't')) break;
                if (ends("ou")) break;
                return;
            case 's':
                if (ends("ism")) break;
                return;
            case 't':
                if (ends("ate")) break;
                if (ends("iti")) break;
                return;
            case 'u':
                if (ends("ous")) break;
                return;
            case 'v':
                if (ends("ive")) break;
                return;
            case 'z':
                if (ends("ize")) break;
                return;
            default:
                return;
        }
        if (m() > 1) {
            k = j;
        }
    }

    /** Removes a final -e if m() &gt; 1, and changes -ll to -l if m() &gt; 1. */
    private void step5() {
        j = k;
        if (b[k] == 'e') {
            int a = m();
            if (a > 1 || (a == 1 && !cvc(k - 1))) {
                k--;
            }
        }
        if (b[k] == 'l' && doublec(k) && m() > 1) {
            k--;
        }
    }
}
