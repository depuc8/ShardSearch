package io.shardsearch.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EnglishAnalyzerTest {

    private final Analyzer analyzer = new EnglishAnalyzer();

    @Test
    void lowercasesStemsAndDropsStopWords() {
        assertEquals(List.of("quick", "brown", "fox", "jump", "over", "lazi", "dog"),
                analyzer.terms("The Quick Brown Fox jumps over the lazy dogs!"));
    }

    @Test
    void stopWordsStillConsumePositions() {
        List<Token> tokens = analyzer.tokens("University of Oxford");
        assertEquals(2, tokens.size());
        assertEquals(new Token("univers", 0, 0, 10), tokens.get(0));
        assertEquals("oxford", tokens.get(1).term());
        assertEquals(2, tokens.get(1).position());
    }

    @Test
    void offsetsPointAtRawText() {
        String text = "Hello, World";
        List<Token> tokens = analyzer.tokens(text);
        assertEquals("World", text.substring(tokens.get(1).startOffset(), tokens.get(1).endOffset()));
    }

    @Test
    void handlesPossessivesAndContractions() {
        assertEquals(List.of("john", "car"), analyzer.terms("John's car"));
        assertEquals(List.of("dont", "stop"), analyzer.terms("don't stop"));
        assertEquals(List.of("john", "car"), analyzer.terms("John’s car"));
    }

    @Test
    void foldsAccents() {
        assertEquals(List.of("cafe", "naiv"), analyzer.terms("Café naïve"));
    }

    @Test
    void splitsOnPunctuationAndKeepsDigits() {
        assertEquals(List.of("x86", "64", "1999", "2000"), analyzer.terms("x86-64 (1999–2000)"));
    }

    @Test
    void dropsOverlongTokens() {
        String junk = "a".repeat(EnglishAnalyzer.MAX_TOKEN_LENGTH + 1);
        assertEquals(List.of("ok"), analyzer.terms(junk + " ok"));
    }

    @Test
    void emptyAndSeparatorOnlyInputs() {
        assertTrue(analyzer.terms("").isEmpty());
        assertTrue(analyzer.terms("  ,,, --- !!! ").isEmpty());
        assertTrue(analyzer.terms("the of and").isEmpty());
    }

    @Test
    void indexAndQueryTimeAgree() {
        // The same surface forms must normalise to the same term no matter where they appear.
        String doc = "Running runners ran; the runner's run.";
        String query = "RUNNING Runners";
        assertTrue(analyzer.terms(doc).containsAll(analyzer.terms(query)));
    }

    @Test
    void configurableWithoutStemmingOrStopWords() {
        Analyzer plain = new EnglishAnalyzer(Set.of(), false);
        assertEquals(List.of("the", "running", "dogs"), plain.terms("The running dogs"));
        assertEquals("english-v1-nostem-nostop", plain.id());
    }
}
