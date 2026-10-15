// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/util/iterator/ByteIterator.java
// Organellium module: neoforge
package team.visceral.organellium.common.util.iterator;

public interface ByteIterator {
    boolean hasNext();

    int nextByteAsInt();
}
