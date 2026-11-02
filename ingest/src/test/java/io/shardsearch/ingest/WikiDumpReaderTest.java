package io.shardsearch.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WikiDumpReaderTest {

    private List<WikiDocument> readSample(boolean links) throws IOException {
        List<WikiDocument> docs = new ArrayList<>();
        try (InputStream in = getClass().getResourceAsStream("/sample-dump.xml");
             WikiDumpReader reader = new WikiDumpReader(in, links)) {
            reader.forEachRemaining(docs::add);
            assertEquals(4, reader.pagesSeen());
            assertEquals(1, reader.redirectsSkipped());
            assertEquals(1, reader.otherNamespaceSkipped());
        }
        return docs;
    }

    @Test
    void keepsOnlyMainNamespaceNonRedirectArticles() throws IOException {
        List<WikiDocument> docs = readSample(false);
        assertEquals(2, docs.size());
        assertEquals("April", docs.get(0).title());
        assertEquals(1, docs.get(0).pageId(), "page id, not revision or contributor id");
        assertEquals("Paris", docs.get(1).title());
        assertEquals(4, docs.get(1).pageId());
    }

    @Test
    void stripsMarkup() throws IOException {
        String text = readSample(false).get(0).text();
        assertTrue(text.startsWith("April is the fourth month of the year in the Julian and Gregorian calendars."), text);
        assertTrue(text.contains("The Month"));
        assertTrue(text.contains("It has 30 days."));
        for (String junk : List.of("{{", "}}", "[[", "]]", "'''", "<ref", "Some source", "wikitable",
                "Category", "Spring flowers", "de:April", "==")) {
            assertFalse(text.contains(junk), () -> "should not contain " + junk + ": " + text);
        }
        String paris = readSample(false).get(1).text();
        assertEquals("Paris is the capital of France. See the website and more.", paris);
    }

    @Test
    void extractsArticleLinks() throws IOException {
        WikiDocument april = readSample(true).get(0);
        assertEquals(List.of("Month", "Julian calendar", "Gregorian calendar"), april.links());
    }

    @Test
    void readsBzip2CompressedDumps(@TempDir Path dir) throws IOException {
        Path bz = dir.resolve("dump.xml.bz2");
        try (InputStream in = getClass().getResourceAsStream("/sample-dump.xml");
             OutputStream out = new BZip2CompressorOutputStream(Files.newOutputStream(bz))) {
            in.transferTo(out);
        }
        List<WikiDocument> docs = new ArrayList<>();
        assertEquals(2, WikiDumpReader.forEach(bz, false, docs::add));
        assertEquals("Paris", docs.get(1).title());
    }
}
