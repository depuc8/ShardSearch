package io.shardsearch.search;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.shardsearch.analysis.EnglishAnalyzer;
import java.util.List;
import org.junit.jupiter.api.Test;

class QueryParserTest {

    private final QueryParser parser = new QueryParser(new EnglishAnalyzer());

    @Test
    void keywordsAreAnalysedAndDeduplicated() {
        Query q = parser.parse("Running the runners RUNNING", Operator.OR);
        assertEquals(List.of("run", "runner"), q.terms());
        assertEquals(Operator.OR, q.operator());
    }

    @Test
    void inlineOperator() {
        assertEquals(Operator.AND, parser.parse("cats AND dogs", Operator.OR).operator());
        assertEquals(List.of("cat", "dog"), parser.parse("cats AND dogs", Operator.OR).terms());
        // lowercase "and" is just a stop word
        assertEquals(Operator.OR, parser.parse("cats and dogs", Operator.OR).operator());
    }

    @Test
    void phrasesKeepStopWordGaps() {
        Query q = parser.parse("\"University of Oxford\" history", Operator.OR);
        assertEquals(1, q.phrases().size());
        assertEquals(List.of("univers", "oxford"), q.phrases().get(0).terms());
        assertArrayEquals(new int[]{0, 2}, q.phrases().get(0).offsets());
        assertEquals(List.of("univers", "oxford", "histori"), q.terms());
        assertTrue(q.isRequired(0));
        assertTrue(!q.isRequired(2));
    }

    @Test
    void titleBoostAddsOptionalTitleClauses() {
        Query q = parser.parse("solar systems", Operator.AND, true);
        assertEquals(List.of("solar", "system", "t:solar", "t:system", "T:solar system"), q.terms());
        assertTrue(q.isRequired(0) && q.isRequired(1));
        assertTrue(!q.isRequired(2) && !q.isRequired(3) && !q.isRequired(4));
    }

    @Test
    void stopWordOnlyQueryIsEmpty() {
        assertTrue(parser.parse("the of and", Operator.OR).isEmpty());
        assertTrue(parser.parse("", Operator.AND).isEmpty());
    }

    @Test
    void unterminatedQuoteRunsToEnd() {
        Query q = parser.parse("\"new york", Operator.OR);
        assertEquals(1, q.phrases().size());
    }
}
