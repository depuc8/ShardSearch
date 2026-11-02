package io.shardsearch.ingest;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Strips MediaWiki markup down to readable plain text.
 *
 * <p>This is a pragmatic cleaner, not a full wikitext parser: it removes templates, tables,
 * references, comments, HTML tags and file/category links, keeps the visible text of wiki
 * links and external links, and drops emphasis and heading markup. Nested templates and
 * tables are handled with a depth-counting scan, which regexes cannot do. Runs in O(n).
 */
public final class WikiTextCleaner {

    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern REF_SELF_CLOSING = Pattern.compile("<ref[^>]*/>", Pattern.CASE_INSENSITIVE);
    private static final Pattern REF = Pattern.compile("<ref[^>]*>.*?</ref\\s*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern DROP_BLOCKS = Pattern.compile(
            "<(math|gallery|timeline|score|syntaxhighlight|source|pre|code|imagemap|hiero|chem|graph)\\b[^>]*>.*?</\\1\\s*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern HTML_TAG = Pattern.compile("</?[a-zA-Z][^>]{0,200}>");
    private static final Pattern EXTERNAL_LINK = Pattern.compile("\\[(?:https?|ftp)://[^\\s\\]]+(?:\\s+([^\\]]*))?\\]");
    private static final Pattern BARE_URL = Pattern.compile("(?:https?|ftp)://\\S+");
    private static final Pattern EMPHASIS = Pattern.compile("'{2,5}");
    private static final Pattern HEADING = Pattern.compile("(?m)^=+\\s*(.*?)\\s*=+\\s*$");
    private static final Pattern MAGIC_WORD = Pattern.compile("__[A-Z]+__");
    private static final Pattern LIST_MARKERS = Pattern.compile("(?m)^[*#:;]+\\s*");
    private static final Pattern ENTITY = Pattern.compile("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);");
    private static final Pattern WHITESPACE = Pattern.compile("[ \\t\\x0B\\f\\r]+");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n\\s*\\n+");

    private static final Map<String, String> NAMED_ENTITIES = Map.ofEntries(
            Map.entry("nbsp", " "), Map.entry("amp", "&"), Map.entry("lt", "<"), Map.entry("gt", ">"),
            Map.entry("quot", "\""), Map.entry("apos", "'"), Map.entry("ndash", "\u2013"),
            Map.entry("mdash", "\u2014"), Map.entry("minus", "-"), Map.entry("times", "\u00d7"),
            Map.entry("deg", "\u00b0"), Map.entry("hellip", "\u2026"), Map.entry("thinsp", " "),
            Map.entry("ensp", " "), Map.entry("emsp", " "), Map.entry("shy", ""), Map.entry("zwj", ""),
            Map.entry("zwnj", ""));

    /** Link prefixes whose target is not article text (lowercase, with trailing colon). */
    private static final List<String> NON_ARTICLE_LINK_PREFIXES = List.of(
            "file:", "image:", "media:", "category:", "wikipedia:", "wp:", "template:", "help:",
            "portal:", "special:", "user:", "talk:", "wikt:", "wiktionary:", "commons:", "s:",
            "q:", "n:", "b:", "v:", "m:", "meta:", "mw:", "d:", ":category:");

    private WikiTextCleaner() {
    }

    /** Returns plain text. */
    public static String clean(String wikitext) {
        return clean(wikitext, null);
    }

    /**
     * Returns plain text, and adds the target of every article link to {@code linksOut} when it
     * is non-null.
     */
    public static String clean(String wikitext, List<String> linksOut) {
        if (wikitext == null || wikitext.isEmpty()) {
            return "";
        }
        String s = COMMENT.matcher(wikitext).replaceAll("");
        s = REF_SELF_CLOSING.matcher(s).replaceAll("");
        s = REF.matcher(s).replaceAll("");
        s = DROP_BLOCKS.matcher(s).replaceAll("");
        s = stripNested(s, "{{", "}}");
        s = stripNested(s, "{|", "|}");
        s = replaceWikiLinks(s, linksOut);
        s = HTML_TAG.matcher(s).replaceAll("");
        s = replaceExternalLinks(s);
        s = BARE_URL.matcher(s).replaceAll("");
        s = HEADING.matcher(s).replaceAll("$1");
        s = EMPHASIS.matcher(s).replaceAll("");
        s = MAGIC_WORD.matcher(s).replaceAll("");
        s = LIST_MARKERS.matcher(s).replaceAll("");
        s = decodeEntities(s);
        s = WHITESPACE.matcher(s).replaceAll(" ");
        s = BLANK_LINES.matcher(s).replaceAll("\n");
        return s.strip();
    }

    /** Removes balanced {@code open ... close} regions, honouring nesting. Unbalanced opens drop to the end. */
    static String stripNested(String s, String open, String close) {
        if (!s.contains(open)) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int depth = 0;
        int i = 0;
        int n = s.length();
        while (i < n) {
            if (s.startsWith(open, i)) {
                depth++;
                i += open.length();
            } else if (depth > 0 && s.startsWith(close, i)) {
                depth--;
                i += close.length();
            } else {
                if (depth == 0) {
                    out.append(s.charAt(i));
                }
                i++;
            }
        }
        return out.toString();
    }

    /**
     * Rewrites {@code [[target|label]]} to {@code label} and {@code [[target]]} to
     * {@code target}; drops file, image and category links entirely, including any nested links
     * inside their captions.
     */
    static String replaceWikiLinks(String s, List<String> linksOut) {
        if (!s.contains("[[")) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        int n = s.length();
        while (i < n) {
            int start = s.indexOf("[[", i);
            if (start < 0) {
                out.append(s, i, n);
                break;
            }
            out.append(s, i, start);
            int end = findLinkEnd(s, start);
            if (end < 0) {
                // unbalanced; drop the brackets and keep going
                i = start + 2;
                continue;
            }
            String inner = s.substring(start + 2, end);
            i = end + 2;
            String lower = inner.stripLeading().toLowerCase(Locale.ROOT);
            if (isNonArticleLink(lower)) {
                continue;
            }
            int pipe = inner.indexOf('|');
            String target = pipe >= 0 ? inner.substring(0, pipe) : inner;
            String label = pipe >= 0 ? inner.substring(pipe + 1) : inner;
            if (label.isEmpty()) {
                label = target; // pipe trick [[Foo (bar)|]]
            }
            int hash = target.indexOf('#');
            String article = (hash >= 0 ? target.substring(0, hash) : target).strip();
            if (linksOut != null && !article.isEmpty()) {
                linksOut.add(normalizeTitle(article));
            }
            // labels may themselves contain links (rare); recurse once
            out.append(label.contains("[[") ? replaceWikiLinks(label, null) : label);
            // link trail: [[bus]]es -> buses, handled naturally because we just append following text
        }
        return out.toString();
    }

    private static int findLinkEnd(String s, int start) {
        int depth = 0;
        int i = start;
        int n = s.length();
        while (i < n - 1) {
            if (s.charAt(i) == '[' && s.charAt(i + 1) == '[') {
                depth++;
                i += 2;
            } else if (s.charAt(i) == ']' && s.charAt(i + 1) == ']') {
                depth--;
                if (depth == 0) {
                    return i;
                }
                i += 2;
            } else {
                i++;
            }
        }
        return -1;
    }

    private static boolean isNonArticleLink(String lowerInner) {
        for (String prefix : NON_ARTICLE_LINK_PREFIXES) {
            if (lowerInner.startsWith(prefix)) {
                return true;
            }
        }
        // interlanguage links such as [[de:Berlin]] or [[zh-yue:...]]
        int colon = lowerInner.indexOf(':');
        if (colon < 2 || colon > 7) {
            return false;
        }
        for (int i = 0; i < colon; i++) {
            char c = lowerInner.charAt(i);
            if (!(c >= 'a' && c <= 'z') && c != '-') {
                return false;
            }
        }
        return true;
    }

    /** Wikipedia title normalisation: first letter upper case, underscores as spaces. */
    public static String normalizeTitle(String title) {
        String t = title.replace('_', ' ').strip();
        if (t.isEmpty()) {
            return t;
        }
        return Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }

    private static String replaceExternalLinks(String s) {
        Matcher m = EXTERNAL_LINK.matcher(s);
        StringBuilder out = new StringBuilder(s.length());
        while (m.find()) {
            String label = m.group(1);
            m.appendReplacement(out, Matcher.quoteReplacement(label == null ? "" : label));
        }
        m.appendTail(out);
        return out.toString();
    }

    static String decodeEntities(String s) {
        if (s.indexOf('&') < 0) {
            return s;
        }
        Matcher m = ENTITY.matcher(s);
        StringBuilder out = new StringBuilder(s.length());
        while (m.find()) {
            String e = m.group(1);
            String rep;
            if (e.charAt(0) == '#') {
                try {
                    int cp = (e.length() > 1 && (e.charAt(1) == 'x' || e.charAt(1) == 'X'))
                            ? Integer.parseInt(e.substring(2), 16)
                            : Integer.parseInt(e.substring(1));
                    rep = Character.isValidCodePoint(cp) ? new String(Character.toChars(cp)) : "";
                } catch (NumberFormatException ex) {
                    rep = m.group();
                }
            } else {
                rep = NAMED_ENTITIES.getOrDefault(e.toLowerCase(Locale.ROOT), m.group());
            }
            m.appendReplacement(out, Matcher.quoteReplacement(rep));
        }
        m.appendTail(out);
        return out.toString();
    }
}
