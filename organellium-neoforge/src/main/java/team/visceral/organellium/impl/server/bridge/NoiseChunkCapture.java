package team.visceral.organellium.impl.server.bridge;

import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;

/**
 * Captures the REAL vanilla {@link NoiseChunk} (and its {@code RandomState})
 * at the moment it is created inside {@link NoiseBasedChunkGenerator}, so the
 * parity gametest can compare the engine's pure aquifer against vanilla's.
 *
 * <p>F8.3a — observación pura (cero riesgo, consistente con la Fase 1): el
 * mixin {@code NoiseBasedChunkGeneratorMixin} rellena este holder; NADA del
 * worldgen vanilla se modifica.</p>
 */
// [DELTA] — F8.3a: captura del NoiseChunk real para paridad.
public final class NoiseChunkCapture {

    private static volatile Captured current;
    private static volatile long worldSeed = -1L;

    private NoiseChunkCapture() {
    }

    public record Captured(NoiseChunk noiseChunk, RandomState randomState, ChunkAccess chunk) {
    }

    /** Called from the {@code RandomState} constructor: remember the world seed
     *  (F8.3b — the engine fill builds its aquifer RNG from the same seed). */
    public static void setWorldSeed(long seed) {
        worldSeed = seed;
    }

    /** The world seed captured from the last {@code RandomState} created. */
    public static long worldSeed() {
        return worldSeed;
    }

    /** Called from doFill HEAD: remember the RandomState + chunk before the
     *  lazy NoiseChunk is created. */
    public static void hold(RandomState randomState, ChunkAccess chunk) {
        // Keep the state around; the full capture lands when createNoiseChunk returns.
        current = new Captured(null, randomState, chunk);
    }

    /** Called from createNoiseChunk RETURN: complete the capture with the real
     *  NoiseChunk. */
    public static void set(ChunkAccess chunk, RandomState randomState, NoiseChunk noiseChunk) {
        current = new Captured(noiseChunk, randomState, chunk);
    }

    public static Captured get() {
        return current;
    }

    public static void clear() {
        current = null;
    }
}
