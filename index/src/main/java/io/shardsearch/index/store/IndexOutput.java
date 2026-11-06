package io.shardsearch.index.store;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;

/** Sequential, buffered file writer that tracks its length and a running CRC32. */
public final class IndexOutput implements Closeable {

    private final OutputStream out;
    private final CRC32 crc = new CRC32();
    private final byte[] buf = new byte[1 << 16];
    private int bufLen;
    private long length;

    public IndexOutput(Path path) throws IOException {
        this.out = new BufferedOutputStream(Files.newOutputStream(path), 1 << 16);
    }

    public long length() {
        return length + bufLen;
    }

    public long checksum() throws IOException {
        flushBuffer();
        return crc.getValue();
    }

    public void writeByte(int b) throws IOException {
        if (bufLen == buf.length) {
            flushBuffer();
        }
        buf[bufLen++] = (byte) b;
    }

    public void writeBytes(byte[] b, int off, int len) throws IOException {
        if (len > buf.length - bufLen) {
            flushBuffer();
            if (len > buf.length) {
                crc.update(b, off, len);
                out.write(b, off, len);
                length += len;
                return;
            }
        }
        System.arraycopy(b, off, buf, bufLen, len);
        bufLen += len;
    }

    public void writeVInt(int v) throws IOException {
        while ((v & ~0x7F) != 0) {
            writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        writeByte(v);
    }

    public void writeVLong(long v) throws IOException {
        while ((v & ~0x7FL) != 0) {
            writeByte((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        writeByte((int) v);
    }

    public void writeInt(int v) throws IOException {
        writeByte(v >>> 24);
        writeByte(v >>> 16);
        writeByte(v >>> 8);
        writeByte(v);
    }

    public void writeLong(long v) throws IOException {
        writeInt((int) (v >>> 32));
        writeInt((int) v);
    }

    public void writeString(String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeVInt(b.length);
        writeBytes(b, 0, b.length);
    }

    private void flushBuffer() throws IOException {
        if (bufLen > 0) {
            crc.update(buf, 0, bufLen);
            out.write(buf, 0, bufLen);
            length += bufLen;
            bufLen = 0;
        }
    }

    @Override
    public void close() throws IOException {
        flushBuffer();
        out.close();
    }
}
