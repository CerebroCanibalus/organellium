// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/util/sorting/AbstractSort.java
// Organellium module: neoforge
package team.visceral.organellium.common.util.sorting;


public class AbstractSort {
    protected static int[] createIndexBuffer(int length) {
        var indices = new int[length];

        for (int i = 0; i < length; i++) {
            indices[i] = i;
        }

        return indices;
    }
}
