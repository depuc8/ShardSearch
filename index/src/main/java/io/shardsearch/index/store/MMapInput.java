package io.shardsearch.index.store;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32;

/**
 * A read-only memory-mapped file. Files larger than 2 GB are mapped as several 1 GB chunks
 * (a single {@link MappedByteBuffer} is int-indexed). Reads are absolute, so one instance is
 * safely shared by any number of threads; per-reader state lives in {@link Cursor}.
 *
 * <p>The OS page cache, not the Java heap, holds postings data: a cold term costs page faults,
 * a hot one costs nothing extra.
 */
public final class MMapInput implements Closeable {

    private static final int CHUNK_BITS = 30;
    private static final long CHUNK_MASK = (1L << CHUNK_BITS) - 1;

    private final Path path;
    private final long length;
    private final ByteBuffer[] chunks;
    private final ByteBuffer single; // fast path when the file fits in one chunk

    public MMapInput(Path path) throws IOException {
        this.path = path;
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            this.length = ch.size();
            int n = (int) ((length + CHUNK_MASK) >>> CHUNK_BITS);
            chunks = new ByteBuffer[Math.max(1, n)];
            if (length == 0) {
                chunks[0] = ByteBuffer.allocate(0);
            }
            for (int i = 0; i < n; i++) {
                long start = (long) i << CHUNK_BITS;
                long size = Math.min(1L << CHUNK_BITS, length - start);
                chunks[i] = ch.map(FileChannel.MapMode.READ_ONLY, start, size);
            }
        }
        single = chunks.length == 1 ? chunks[0] : null;
    }

    public long length() {
        return length;
    }

    public Path path() {
        return path;
    }

    public byte readByte(long pos) {
        if (single != null) {
            return single.get((int) pos);
        }
        return chunks[(int) (pos >>> CHUNK_BITS)].get((int) (pos & CHUNK_MASK));
    }

    public int readInt(long pos) {
        return ((readByte(pos) & 0xFF) << 24) | ((readByte(pos + 1) & 0xFF) << 16)
                | ((readByte(pos + 2) & 0xFF) << 8) | (readByte(pos + 3) & 0xFF);
    }

    public long readLong(long pos) {
        return ((long) readInt(pos) << 32) | (readInt(pos + 4) & 0xFFFFFFFFL);
    }

    public void readBytes(long pos, byte[] dst, int off, int len) {
        for (int i = 0; i < len; i++) {
            dst[off + i] = readByte(pos + i);
        }
    }

    /** CRC32 of the whole file, for verifying checksums on open. */
    public long checksum() {
        CRC32 crc = new CRC32();
        for (ByteBuffer c : chunks) {
            crc.update(c.duplicate().clear());
        }
        return crc.getValue();
    }

    public Cursor cursor(long pos) {
        return new Cursor(this, pos);
    }

    @Override
    public void close() {
        // mapped buffers are unmapped by the GC; nothing to do explicitly
    }

    /** Sequential reader over an {@link MMapInput}; not thread-safe, cheap to create. */
    public static final class Cursor {
        private final MMapInput in;
        private long pos;

        Cursor(MMapInput in, long pos) {
            this.in = in;
            this.pos = pos;
        }

        public long position() {
            return pos;
        }

        public void seek(long p) {
            pos = p;
        }

        public byte readByte() {
            return in.readByte(pos++);
        }

        public int readVInt() {
            byte b = in.readByte(pos++);
            int v = b & 0x7F;
            int shift = 7;
            while (b < 0) {
                b = in.readByte(pos++);
                v |= (b & 0x7F) << shift;
                shift += 7;
            }
            return v;
        }

        public long readVLong() {
            byte b = in.readByte(pos++);
            long v = b & 0x7FL;
            int shift = 7;
            while (b < 0) {
                b = in.readByte(pos++);
                v |= (b & 0x7FL) << shift;
                shift += 7;
            }
            return v;
        }

        /** Skips {@code n} vbyte-encoded values without decoding them. */
        public void skipVInts(int n) {
            for (int i = 0; i < n; i++) {
                while (in.readByte(pos++) < 0) {
                    // continuation byte
                }
            }
        }

        public int readInt() {
            int v = in.readInt(pos);
            pos += 4;
            return v;
        }

        public long readLong() {
            long v = in.readLong(pos);
            pos += 8;
            return v;
        }

        public String readString() {
            int len = readVInt();
            byte[] b = new byte[len];
            in.readBytes(pos, b, 0, len);
            pos += len;
            return new String(b, StandardCharsets.UTF_8);
        }
    }
}
