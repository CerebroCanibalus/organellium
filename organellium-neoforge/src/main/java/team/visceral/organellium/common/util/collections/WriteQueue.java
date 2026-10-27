// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/util/collections/WriteQueue.java
// Organellium module: neoforge
package team.visceral.organellium.common.util.collections;

import org.jetbrains.annotations.NotNull;

public interface WriteQueue<E> {
    void ensureCapacity(int numElements);

    void enqueue(@NotNull E e);
}
