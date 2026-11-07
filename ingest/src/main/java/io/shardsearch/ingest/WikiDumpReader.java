package io.shardsearch.ingest;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import java.util.zip.GZIPInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;

/**
 * Stream-parses a MediaWiki XML export ({@code pages-articles.xml[.bz2|.gz]}) one page at a time
 * with StAX. Memory use is bounded by the largest single page, never by the dump size.
 *
 * <p>Only main-namespace articles are returned; redirects and pages whose cleaned text is empty
 * are skipped.
 */
public final class WikiDumpReader implements Iterator<WikiDocument>, Closeable {

    static {
        // Wikipedia dumps exceed the JDK's default XML entity/size limits; lift them.
        System.setProperty("jdk.xml.totalEntitySizeLimit", "0");
        System.setProperty("jdk.xml.maxGeneralEntitySizeLimit", "0");
        System.setProperty("jdk.xml.entityExpansionLimit", "0");
        System.setProperty("jdk.xml.maxElementDepth", "0");
    }

    private final InputStream in;
    private final XMLStreamReader xml;
    private final boolean extractLinks;
    private boolean cleanText = true;
    private WikiDocument next;
    private long pagesSeen;
    private long redirectsSkipped;
    private long otherNamespaceSkipped;

    public WikiDumpReader(InputStream raw, boolean extractLinks) throws IOException {
        this.in = raw;
        this.extractLinks = extractLinks;
        XMLInputFactory factory = XMLInputFactory.newInstance();
        factory.setProperty(XMLInputFactory.IS_COALESCING, true);
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try {
            this.xml = factory.createXMLStreamReader(raw, "UTF-8");
        } catch (XMLStreamException e) {
            throw new IOException("cannot open XML stream", e);
        }
    }

    /**
     * When false, {@link WikiDocument#text()} is the raw wikitext and the caller is expected to run
     * {@link WikiTextCleaner} itself (lets the indexer clean on many threads while one thread parses).
     */
    public WikiDumpReader rawText() {
        this.cleanText = false;
        return this;
    }

    /** Opens a dump file, transparently decompressing {@code .bz2} (multi-stream) and {@code .gz}. */
    public static WikiDumpReader open(Path path, boolean extractLinks) throws IOException {
        return new WikiDumpReader(openMaybeCompressed(path), extractLinks);
    }

    public static InputStream openMaybeCompressed(Path path) throws IOException {
        InputStream raw = new BufferedInputStream(Files.newInputStream(path), 1 << 20);
        String name = path.getFileName().toString();
        if (name.endsWith(".bz2")) {
            return new BufferedInputStream(new BZip2CompressorInputStream(raw, true), 1 << 20);
        }
        if (name.endsWith(".gz")) {
            return new BufferedInputStream(new GZIPInputStream(raw, 1 << 16), 1 << 20);
        }
        return raw;
    }

    /** Streams every article in the file to {@code consumer}; returns the number delivered. */
    public static long forEach(Path path, boolean extractLinks, Consumer<WikiDocument> consumer) throws IOException {
        long n = 0;
        try (WikiDumpReader reader = open(path, extractLinks)) {
            while (reader.hasNext()) {
                consumer.accept(reader.next());
                n++;
            }
        }
        return n;
    }

    /** A lazily evaluated stream over the dump; close it to release the file. */
    public Stream<WikiDocument> stream() {
        return StreamSupport.stream(Spliterators.spliteratorUnknownSize(this, Spliterator.ORDERED | Spliterator.NONNULL), false)
                .onClose(() -> {
                    try {
                        close();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
    }

    @Override
    public boolean hasNext() {
        if (next == null) {
            try {
                next = readNextArticle();
            } catch (XMLStreamException e) {
                throw new IllegalStateException("malformed dump near page " + pagesSeen, e);
            }
        }
        return next != null;
    }

    @Override
    public WikiDocument next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        WikiDocument d = next;
        next = null;
        return d;
    }

    public long pagesSeen() {
        return pagesSeen;
    }

    public long redirectsSkipped() {
        return redirectsSkipped;
    }

    public long otherNamespaceSkipped() {
        return otherNamespaceSkipped;
    }

    private WikiDocument readNextArticle() throws XMLStreamException {
        while (xml.hasNext()) {
            int event = xml.next();
            if (event == XMLStreamConstants.START_ELEMENT && "page".equals(xml.getLocalName())) {
                WikiDocument doc = readPage();
                if (doc != null) {
                    return doc;
                }
            }
        }
        return null;
    }

    /** Reads one {@code <page>} element; returns null if it should be skipped. */
    private WikiDocument readPage() throws XMLStreamException {
        pagesSeen++;
        String title = null;
        int ns = -1;
        long id = -1;
        boolean redirect = false;
        String text = null;
        int depth = 1;
        while (depth > 0 && xml.hasNext()) {
            int event = xml.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                String name = xml.getLocalName();
                switch (name) {
                    case "title" -> title = xml.getElementText();
                    case "ns" -> ns = Integer.parseInt(xml.getElementText().trim());
                    case "id" -> {
                        // the first <id> directly under <page> is the page id; later ones are revision/contributor ids
                        if (id < 0 && depth == 1) {
                            id = Long.parseLong(xml.getElementText().trim());
                        } else {
                            depth++;
                        }
                    }
                    case "redirect" -> {
                        redirect = true;
                        depth++;
                    }
                    case "text" -> text = xml.getElementText();
                    default -> depth++;
                }
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                depth--;
            }
        }
        if (ns != 0) {
            otherNamespaceSkipped++;
            return null;
        }
        if (redirect || (text != null && text.regionMatches(true, 0, "#REDIRECT", 0, 9))) {
            redirectsSkipped++;
            return null;
        }
        if (!cleanText) {
            return text == null || text.isEmpty() ? null : new WikiDocument(id, title, text);
        }
        List<String> links = extractLinks ? new ArrayList<>() : null;
        String clean = WikiTextCleaner.clean(text, links);
        if (clean.isEmpty()) {
            return null;
        }
        return new WikiDocument(id, title, clean, links == null ? List.of() : links);
    }

    @Override
    public void close() throws IOException {
        try {
            xml.close();
        } catch (XMLStreamException e) {
            throw new IOException(e);
        } finally {
            in.close();
        }
    }
}
