package io.shardsearch.search;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.shardsearch.analysis.EnglishAnalyzer;
import java.util.List;
import org.junit.jupiter.api.Test;

class SnippetGeneratorTest {

    private final SnippetGenerator gen = new SnippetGenerator(new EnglishAnalyzer(), 12, 120);

    @Test
    void highlightsQueryTermsInBestWindow() {
        String text = "Filler words at the start. ".repeat(20)
                + "The Eiffel Tower is a wrought-iron tower in Paris. " + "More filler. ".repeat(20);
        String s = gen.snippet(text, List.of("eiffel", "tower", "pari"));
        assertTrue(s.contains("<b>Eiffel</b> <b>Tower</b>"), s);
        assertTrue(s.contains("<b>Paris</b>"), s);
        assertTrue(s.startsWith("…"), s);
    }

    @Test
    void escapesHtml() {
        String s = gen.snippet("a <script>alert(1)</script> tower", List.of("tower"));
        assertTrue(s.contains("&lt;script&gt;"), s);
        assertTrue(s.contains("<b>tower</b>"), s);
    }

    @Test
    void noMatchReturnsLeadingText() {
        String s = gen.snippet("Just some text here.", List.of("zebra"));
        assertTrue(s.startsWith("Just some"), s);
    }
}
