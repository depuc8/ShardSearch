package io.shardsearch.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.shardsearch.index.store.VByte;
import java.util.Arrays;
import java.util.Random;
import java.util.TreeSet;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/** Property tests: encode then decode random sorted docID lists and get the same list back. */
class VByteRoundTripTest {

    private static final Random SEEDS = new Random(20261214);

    private static int[] randomSortedList(Random rnd) {
        int shape = rnd.nextInt(5);
        int n = switch (shape) {
            case 0 -> 0;                        // empty
            case 1 -> 1;                        // singleton
            default -> rnd.nextInt(5000);
        };
        TreeSet<Integer> set = new TreeSet<>();
        while (set.size() < n) {
            int v = switch (shape) {
                case 2 -> rnd.nextInt(n * 2 + 1);                 // dense: gaps of 1-2
                case 3 -> rnd.nextInt(Integer.MAX_VALUE);         // very large gaps
                default -> rnd.nextInt(1 << rnd.nextInt(31));     // mixed magnitudes
            };
            set.add(v);
        }
        return set.stream().mapToInt(Integer::intValue).toArray();
    }

    @RepeatedTest(500)
    void randomSortedListsRoundTrip() {
        Random rnd = new Random(SEEDS.nextLong());
        int[] list = randomSortedList(rnd);
        byte[] enc = VByte.encodeSortedGaps(list, list.length);
        assertArrayEquals(list, VByte.decodeSortedGaps(enc));
    }

    @Test
    void extremes() {
        int[][] cases = {
                {}, {0}, {Integer.MAX_VALUE}, {0, Integer.MAX_VALUE}, {0, 1, 2, 3},
                {127, 128, 16383, 16384, 2097151, 2097152, 268435455, 268435456, Integer.MAX_VALUE}
        };
        for (int[] c : cases) {
            assertArrayEquals(c, VByte.decodeSortedGaps(VByte.encodeSortedGaps(c, c.length)), Arrays.toString(c));
        }
    }

    @Test
    void sizes() {
        assertEquals(1, VByte.size(0));
        assertEquals(1, VByte.size(127));
        assertEquals(2, VByte.size(128));
        assertEquals(5, VByte.size(Integer.MAX_VALUE));
        assertEquals(5, VByte.size(-1));
    }

    @Test
    void gapsCompressDenseLists() {
        int[] dense = new int[10_000];
        for (int i = 0; i < dense.length; i++) {
            dense[i] = 1_000_000 + i * 3;
        }
        byte[] enc = VByte.encodeSortedGaps(dense, dense.length);
        // 4 bytes/int raw vs ~1 byte/gap
        assertEquals(true, enc.length < dense.length * 1.01 + 8, "encoded " + enc.length);
    }

    @Test
    void rejectsUnsorted() {
        assertThrows(IllegalArgumentException.class, () -> VByte.encodeSortedGaps(new int[]{5, 3}, 2));
    }
}
