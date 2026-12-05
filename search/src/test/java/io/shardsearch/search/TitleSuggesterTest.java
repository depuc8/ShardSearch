package io.shardsearch.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.shardsearch.analysis.EnglishAnalyzer;
import io.shardsearch.index.DiskSegment;
import io.shardsearch.index.IndexDocument;
import io.shardsearch.index.MemoryIndex;
import io.shardsearch.index.SegmentWriter;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TitleSuggesterTest {

    @TempDir
    Path tmp;

    @Test
    void completesTitlesByPrefixRankedByLength() throws Exception {
        MemoryIndex m = new MemoryIndex(new EnglishAnalyzer());
        m.add(new IndexDocument(1, "Solar System", "planets ".repeat(50)));
        m.add(new IndexDocument(2, "Solar power", "sun ".repeat(10)));
        m.add(new IndexDocument(3, "Solar System objects", "rock ".repeat(5)));
        m.add(new IndexDocument(4, "Lunar eclipse", "moon"));
        m.add(new IndexDocument(5, "Running", "legs ".repeat(3)));
        SegmentWriter.write(m, tmp, "_0");
        TitleSuggester s = new TitleSuggester(List.of(DiskSegment.open(tmp.resolve("_0"))), new EnglishAnalyzer());

        assertEquals(List.of("Solar System", "Solar power", "Solar System objects"), titles(s.suggest("sol", 5)));
        assertEquals(List.of("Solar System", "Solar System objects"), titles(s.suggest("Solar sys", 5)));
        assertEquals(List.of("Solar System"), titles(s.suggest("solar sys", 1)));
        assertEquals(List.of("Running"), titles(s.suggest("run", 5)));
        assertTrue(s.suggest("zzz", 5).isEmpty());
        assertTrue(s.suggest("the", 5).isEmpty());
    }

    private static List<String> titles(List<TitleSuggester.Suggestion> l) {
        return l.stream().map(TitleSuggester.Suggestion::title).toList();
    }
}
