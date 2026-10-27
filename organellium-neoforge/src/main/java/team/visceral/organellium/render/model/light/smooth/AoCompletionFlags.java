// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/model/light/smooth/AoCompletionFlags.java
// Organellium module: neoforge
package team.visceral.organellium.render.model.light.smooth;

/**
 * Bit flags to indicate which light properties have been computed for a given face.
 */
class AoCompletionFlags {
    /**
     * The light data has been retrieved from the cache.
     */
    public static final int HAS_LIGHT_DATA = 0b01;

    /**
     * The light data has been unpacked into normalized floating point values.
     */
    public static final int HAS_UNPACKED_LIGHT_DATA = 0b10;
}
