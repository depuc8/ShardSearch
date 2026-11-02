package io.shardsearch.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class WikiTextCleanerTest {

    @Test
    void removesNestedTemplates() {
        assertEquals("before after", WikiTextCleaner.clean("before {{a|{{b|{{c}}}}|d}}after"));
    }

    @Test
    void unbalancedTemplateDropsRest() {
        assertEquals("keep", WikiTextCleaner.clean("keep {{broken template without end"));
    }

    @Test
    void linkForms() {
        List<String> links = new ArrayList<>();
        assertEquals("cats and the dog house buses",
                WikiTextCleaner.clean("[[cat]]s and the [[Dog|dog]] [[house#History|house]] [[bus]]es", links));
        assertEquals(List.of("Cat", "Dog", "House", "Bus"), links);
    }

    @Test
    void dropsFileLinksWithNestedLinks() {
        assertEquals("a b", WikiTextCleaner.clean("a [[Image:x.png|thumb|A [[nested]] caption]] b"));
    }

    @Test
    void entitiesAndComments() {
        assertEquals("A & B – C", WikiTextCleaner.clean("A &amp; B <!-- hidden --> &ndash; C"));
        assertEquals("é", WikiTextCleaner.clean("&#233;"));
        assertEquals("é", WikiTextCleaner.clean("&#xE9;"));
    }

    @Test
    void dropsMathAndRefs() {
        assertEquals("Energy is E.", WikiTextCleaner.clean("Energy is <math>E=mc^2</math>E.<ref name=\"x\"/>"));
    }

    @Test
    void emptyInput() {
        assertEquals("", WikiTextCleaner.clean(null));
        assertEquals("", WikiTextCleaner.clean(""));
    }
}
