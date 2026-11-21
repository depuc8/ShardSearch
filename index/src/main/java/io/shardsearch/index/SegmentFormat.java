package io.shardsearch.index;

/**
 * On-disk segment layout, version 1. A segment is a directory of write-once files:
 *
 * <pre>
 *  postings.doc   per term, per doc: vint((docGap &lt;&lt; 1) | (freq == 1 ? 1 : 0)) [vint freq if != 1]
 *  postings.pos   per term, per doc, per occurrence: vint position gap (first one absolute)
 *  postings.skp   per term with &gt; SKIP_INTERVAL docs: one 28-byte entry per block of
 *                 SKIP_INTERVAL docs (the last block may be shorter): int lastDocInBlock,
 *                 long docsFileOffset, long posFileOffset (both relative to the term's start,
 *                 pointing just past the block), int impactsOffset, int impactsCount; then the
 *                 impacts of every block: vint tf, vint docLen pairs forming the block's Pareto
 *                 frontier, which gives Block-Max WAND an exact per-block max score.
 *  terms.dict     sorted terms: string term, vint df, vlong totalTf, vint maxTf, vint minDocLen,
 *                 vlong docsOffset, vlong posOffset, vlong skipOffset+1 (0 = no skip data)
 *  doclens.dat    int per doc: number of indexed tokens
 *  globalids.dat  long per doc: corpus-wide document id
 *  store.dat      per doc: DEFLATE(UTF-8(title + '\0' + text))
 *  store.idx      long per doc + 1: offsets into store.dat
 *  segment.meta   int magic, int version, string analyzerId, vint docCount, vlong totalTokens,
 *                 vint termCount, vint fileCount, then per file: string name, vlong length,
 *                 vlong crc32; footer: long crc32 of everything before it
 * </pre>
 *
 * segment.meta is written last and atomically renamed into place: a segment without it is
 * incomplete and is ignored. Readers reject unknown versions.
 *
 * <p>History: v1 had 20-byte skip entries for full blocks only; v2 adds per-block impacts and an
 * entry for the final partial block.
 */
public final class SegmentFormat {

    private SegmentFormat() {
    }

    public static final int MAGIC = 0x53485347; // "SHSG"
    public static final int VERSION = 2;
    public static final int SKIP_INTERVAL = 128;
    public static final int SKIP_ENTRY_BYTES = 28;

    public static final String DOCS = "postings.doc";
    public static final String POSITIONS = "postings.pos";
    public static final String SKIPS = "postings.skp";
    public static final String DICT = "terms.dict";
    public static final String DOC_LENGTHS = "doclens.dat";
    public static final String GLOBAL_IDS = "globalids.dat";
    public static final String STORE = "store.dat";
    public static final String STORE_INDEX = "store.idx";
    public static final String META = "segment.meta";

    public static final String[] DATA_FILES = {DOCS, POSITIONS, SKIPS, DICT, DOC_LENGTHS, GLOBAL_IDS, STORE, STORE_INDEX};
}
