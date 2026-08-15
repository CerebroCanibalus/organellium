package team.visceral.organellium.engine.random;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Port of Minecraft's {@code PositionalRandomFactory} (1.21.1) — derives
 * deterministic per-position random sources for noise.
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>{@code at(x,y,z)} = {@code new XoroshiroRandomSource(Mth.getSeed(x,y,z) ^ seedLo, seedHi)}</li>
 *   <li>{@code withSeed(seed)} = {@code new XoroshiroRandomSource(seed ^ seedLo, seed ^ seedHi)}</li>
 *   <li>{@code fromHashOf(name)} = {@code new XoroshiroRandomSource(seedFromHashOf(name).xor(seedLo, seedHi))}</li>
 *   <li>created by {@code XoroshiroRandomSource.forkPositional()} from two
 *       {@code nextLong()}s of the parent state (deterministic chain).</li>
 * </ul>
 */
// [DELTA] — F8.1: positional factory de MC portado (semillas por posición).
public final class PositionalRandomFactory {

    private final long seedLo;
    private final long seedHi;

    PositionalRandomFactory(long seedLo, long seedHi) {
        this.seedLo = seedLo;
        this.seedHi = seedHi;
    }

    /** MC {@code fromSeed(long)} — mixSeed as the base seed half. */
    public static PositionalRandomFactory fromSeed(long seed) {
        return new PositionalRandomFactory(RandomSupport.mixSeed(seed), 0L);
    }

    /** MC {@code at(x,y,z)} — deterministic per-position source. */
    public XoroshiroRandomSource at(int x, int y, int z) {
        long l = CoordHash.getSeed(x, y, z) ^ seedLo;
        return new XoroshiroRandomSource(l, seedHi);
    }

    /** MC {@code withSeed(seed)} — deterministic per-name source. */
    public XoroshiroRandomSource withSeed(long seed) {
        return new XoroshiroRandomSource(seed ^ seedLo, seed ^ seedHi);
    }

    /**
     * MC {@code fromHashOf(String)} — MD5-hashed name source
     * ({@code RandomSupport.seedFromHashOf} + {@code Seed128bit.xor}).
     * Uses the JDK {@code MessageDigest} (Guava's {@code Hashing.md5()} is the
     * same MD5); big-endian {@code Longs.fromBytes} byte order.
     */
    public XoroshiroRandomSource fromHashOf(String name) {
        byte[] digest = md5(name.getBytes(StandardCharsets.UTF_8));
        long lo = fromBytes(digest, 0);
        long hi = fromBytes(digest, 8);
        return new XoroshiroRandomSource(lo ^ seedLo, hi ^ seedHi);
    }

    /** MC {@code withSeed(String)} — kept for API parity (uses the real MD5
     *  hash now, matching {@code fromHashOf}). */
    public XoroshiroRandomSource withSeed(String name) {
        return fromHashOf(name);
    }

    private static byte[] md5(byte[] input) {
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            return md5.digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 not available", e);
        }
    }

    /** MC {@code Longs.fromBytes} — big-endian long from 8 bytes. */
    private static long fromBytes(byte[] bytes, int offset) {
        long value = 0L;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (bytes[offset + i] & 0xFFL);
        }
        return value;
    }
}

