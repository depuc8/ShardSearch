package io.shardsearch.index;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** An opened index directory: its manifest and the live segments it names. */
public final class Index implements Closeable {

    private final Path dir;
    private final IndexManifest manifest;
    private final List<DiskSegment> segments;

    private Index(Path dir, IndexManifest manifest, List<DiskSegment> segments) {
        this.dir = dir;
        this.manifest = manifest;
        this.segments = segments;
    }

    public static Index open(Path dir, boolean verifyChecksums) throws IOException {
        IndexManifest m = IndexManifest.read(dir);
        List<DiskSegment> segs = new ArrayList<>();
        for (String name : m.segments()) {
            DiskSegment s = DiskSegment.open(dir.resolve(name), verifyChecksums);
            if (!s.analyzerId().equals(m.analyzerId())) {
                throw new DiskSegment.CorruptIndexException("segment " + name + " built with analyzer "
                        + s.analyzerId() + " but index uses " + m.analyzerId());
            }
            segs.add(s);
        }
        return new Index(dir, m, List.copyOf(segs));
    }

    public static Index open(Path dir) throws IOException {
        return open(dir, true);
    }

    public Path directory() {
        return dir;
    }

    public IndexManifest manifest() {
        return manifest;
    }

    public List<DiskSegment> segments() {
        return segments;
    }

    public long docCount() {
        long n = 0;
        for (DiskSegment s : segments) {
            n += s.docCount();
        }
        return n;
    }

    public long sizeBytes() {
        long n = 0;
        for (DiskSegment s : segments) {
            n += s.sizeBytes();
        }
        return n;
    }

    @Override
    public void close() {
        segments.forEach(DiskSegment::close);
    }
}
