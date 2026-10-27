// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/util/collections/ReadQueue.java
// Organellium module: neoforge
package team.visceral.organellium.common.util.collections;

import org.jetbrains.annotations.Nullable;

public interface ReadQueue<E> {
    @Nullable E dequeue();
}
