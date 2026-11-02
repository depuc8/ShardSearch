package io.shardsearch.ingest;

import java.util.List;

/**
 * A cleaned Wikipedia article.
 *
 * @param pageId the Wikipedia page id from the dump
 * @param title  the article title
 * @param text   plain text with markup stripped
 * @param links  titles of the articles this page links to (for the link-graph mining job);
 *               empty when link extraction is turned off
 */
public record WikiDocument(long pageId, String title, String text, List<String> links) {

    public WikiDocument(long pageId, String title, String text) {
        this(pageId, title, text, List.of());
    }
}
