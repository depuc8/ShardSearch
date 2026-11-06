package io.shardsearch.index.store;

import java.io.ByteArrayOutputStream;

/**
 * Variable-byte integer coding: 7 data bits per byte, high bit set on every byte except the
 * last. Small numbers (like gaps between neighbouring docIDs) take one byte; an int never takes
 * more than five. Values are treated as unsigned.
 */
public final class VByte {

    private VByte() {
    }

    /** Bytes needed to encode {@code v} as an unsigned int. */
    public static int size(int v) {
        if ((v & ~0x7F) == 0) {
            return 1;
        }
        if ((v & ~0x3FFF) == 0) {
            return 2;
        }
        if ((v & ~0x1FFFFF) == 0) {
            return 3;
        }
        if ((v & ~0xFFFFFFF) == 0) {
            return 4;
        }
        return 5;
    }

    public static void write(ByteArrayOutputStream out, int v) {
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    /** Encodes a sorted docID list as vbyte gaps (the first value is a gap from 0). */
    public static byte[] encodeSortedGaps(int[] sorted, int len) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(len + 8);
        write(out, len);
        int prev = 0;
        for (int i = 0; i < len; i++) {
            int v = sorted[i];
            if (i > 0 && v <= prev) {
                throw new IllegalArgumentException("not strictly increasing at " + i);
            }
            write(out, v - prev);
            prev = v;
        }
        return out.toByteArray();
    }

    /** Inverse of {@link #encodeSortedGaps}. */
    public static int[] decodeSortedGaps(byte[] data) {
        int[] pos = {0};
        int len = read(data, pos);
        int[] out = new int[len];
        int prev = 0;
        for (int i = 0; i < len; i++) {
            prev += read(data, pos);
            out[i] = prev;
        }
        return out;
    }

    public static int read(byte[] data, int[] pos) {
        int p = pos[0];
        byte b = data[p++];
        int v = b & 0x7F;
        int shift = 7;
        while (b < 0) {
            b = data[p++];
            v |= (b & 0x7F) << shift;
            shift += 7;
        }
        pos[0] = p;
        return v;
    }
}
