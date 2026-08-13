package team.visceral.organellium.engine.light;

/**
 * Word-Level Parallelism (WLP) primitives for light propagation.
 *
 * <p>Light levels (0-15) fit in a 4-bit nibble; a {@code long} holds 16 levels
 * packed as 16 nibbles (channel {@code i} at bits {@code 4i..4i+3}). All
 * propagation operations (decrement, compare, max, subtract-opacity) are computed
 * component-wise on the whole word with a few arithmetic/bitwise ops — no loop per
 * block. This is SIMD-by-software in pure Java, portable and testable.</p>
 *
 * <p><b>Two-half pattern</b>: channels at odd nibble positions (bits 4-7 of each
 * byte) are processed by shifting the word 4 bits right, operating, and shifting
 * back. Single-pass versions silently corrupt odd channels — keep the two halves.</p>
 *
 * <p>Technique source: mikolalysenko, "Voxel lighting" (0fps.net, 2018)
 * — https://0fps.net/2018/02/21/voxel-lighting/ (word-level parallelism).
 * Formulas verified in Java before coding (see ENGINE-BENCHMARK.md §3).</p>
 */
// [DELTA] — Organellium Engine (F8): WLP para luz (0fps.net).
public final class LightBits {

    /** 0x0F in every byte: extracts the low nibble (even channels) of each byte. */
    private static final long NIBBLE_MASK = 0x0F0F0F0F0F0F0F0FL;
    /** Borrow guard: a 1-bit above each nibble so borrows stay local (bit 5 of each byte). */
    private static final long BORROW_GUARD = 0x2020202020202020L;
    /** Carry mask: bit 4 of each byte — where underflow happened. */
    private static final long CARRY_MASK = 0x1010101010101010L;
    /** 1 in the low bit of every byte: decrement every channel by 1. */
    private static final long ONE_PER_BYTE = 0x0101010101010101L;
    /** 1 in the low bit of every nibble (both even and odd). */
    private static final long NIBBLE_LOW_BITS = 0x1111111111111111L;

    private LightBits() {
    }

    /** The packed 16-channel level at position {@code channel} (0-15). */
    public static int get(long packed, int channel) {
        return (int) ((packed >>> (4 * channel)) & 0xF);
    }

    /** Packs a level into channel {@code channel} (0-15). */
    public static long set(long packed, int channel, int level) {
        int shift = 4 * channel;
        return (packed & ~(0xFL << shift)) | (((long) (level & 0xF)) << shift);
    }

    /** All 16 channels at the same level. */
    public static long fill(int level) {
        return (level & 0xF) * 0x1111111111111111L;
    }

    /**
     * Component-wise decrement-and-saturate: every channel loses 1, clamped at 0.
     * This is "propagate light to the next block" for all 16 levels at once.
     */
    public static long decrement(long packed) {
        return decrementHalf(packed) | (decrementHalf(packed >>> 4) << 4);
    }

    private static long decrementHalf(long half) {
        long d = ((half & NIBBLE_MASK) | BORROW_GUARD) - ONE_PER_BYTE;
        long underflow = d & CARRY_MASK;
        return (d + (underflow >>> 4)) & NIBBLE_MASK;
    }

    /**
     * Component-wise saturated subtraction: {@code max(0, x - y)} per channel.
     * Used to apply lightBlock (opacity) to a packed row in one operation.
     *
     * <p>{@code (x|GUARD) - y} is exact where x ≥ y (guard absorbs the borrow);
     * where x < y the guard arithmetic yields garbage, so lessThan is used as a
     * mask to force those channels to 0.</p>
     */
    public static long subtractSaturate(long packed, long opacityPacked) {
        long less = lessThan(packed, opacityPacked);
        long value = subtractValueHalf(packed, opacityPacked)
                | (subtractValueHalf(packed >>> 4, opacityPacked >>> 4) << 4);
        return value & ~less;
    }

    private static long subtractValueHalf(long x, long y) {
        return (((x & NIBBLE_MASK) | BORROW_GUARD) - (y & NIBBLE_MASK)) & NIBBLE_MASK;
    }

    /**
     * Component-wise less-than: returns a word where each channel is 0xF if
     * {@code a} channel < {@code b} channel, 0 otherwise.
     */
    public static long lessThan(long a, long b) {
        return lessThanHalf(a, b) | (lessThanHalf(a >>> 4, b >>> 4) << 4);
    }

    private static long lessThanHalf(long a, long b) {
        long d = (((a & NIBBLE_MASK) | BORROW_GUARD) - (b & NIBBLE_MASK)) & CARRY_MASK;
        return (d >>> 1) | (d >>> 2) | (d >>> 3) | (d >>> 4);
    }

    /**
     * Component-wise maximum: {@code a} where a ≥ b, else {@code b}, per channel.
     */
    public static long max(long a, long b) {
        return a ^ ((a ^ b) & lessThan(a, b));
    }

    /**
     * Number of channels with level &gt; 0. Non-cascading spread: each nibble sets
     * its own low bit if any of its 4 bits is set (never leaks into neighbours).
     */
    public static int countLit(long packed) {
        long spread = packed | (packed >>> 1) | (packed >>> 2) | (packed >>> 3);
        return Long.bitCount(spread & NIBBLE_LOW_BITS);
    }
}
