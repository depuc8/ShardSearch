package io.shardsearch.index;

import java.util.Arrays;

/** A growable primitive int array, avoiding boxed Integer lists on the indexing hot path. */
final class IntList {
    int[] a;
    int size;

    IntList() {
        this(4);
    }

    IntList(int capacity) {
        a = new int[Math.max(1, capacity)];
    }

    void add(int v) {
        if (size == a.length) {
            a = Arrays.copyOf(a, a.length + (a.length >> 1) + 1);
        }
        a[size++] = v;
    }

    int get(int i) {
        return a[i];
    }

    int size() {
        return size;
    }

    long bytes() {
        return 16L + 4L * a.length;
    }
}
