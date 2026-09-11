// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.phase;

import net.minecraft.world.level.chunk.ChunkAccess;
import team.visceral.cytoplasm.engine.bridge.CytoplasmChunkStatus;
import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.cytoplasm.scheduler.ticket.TicketType;
import team.visceral.cytoplasm.scheduler.util.Cancellable;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

/**
 * FASE 2.2 — vanilla NOISE phase wrapped as a {@link CytoplasmChunkStatus}.
 *
 * <p>Vanilla {@code ChunkGenerator.populateNoise} is the third worldgen phase
 * (after STRUCTURE_STARTS and BIOMES). It computes the 3D density noise that
 * drives terrain shape. The phase is <i>embarrassingly parallel</i> across
 * chunks (no neighbour dependencies for the per-cell noise sampling), making
 * it ideal for Cytoplasm's GPU lane routing.</p>
 *
 * <p>NOISE depends on BIOMES (vanilla order: STRUCTURE_STARTS -> BIOMES ->
 * NOISE -> SURFACE -> ...). The wrapper declares this dependency so Cytoplasm's
 * scheduler can wire {@code attachDependency} automatically when this status
 * is used in an {@link team.visceral.cytoplasm.scheduler.async.AsyncScheduler}.</p>
 *
 * <p><b>Execution path</b>: the actual NOISE computation is significantly more
 * complex than BIOMES — it requires the {@code ChunkGenerator} instance,
 * {@code NoiseGeneratorSettings}, {@code RandomState}, and several
 * height-cell parameters. FASE 2.2.7 ships this wrapper as <i>metadata-only</i>
 * (the registry catalogs it for telemetry and lane routing, but the upgrade
 * execution is a placeholder). FASE 2.3+ will wire the actual upgrade via
 * {@code AsyncScheduler.scheduleUpgrade} with the full context, invoking
 * vanilla noise computation via the FastNoise bypass when available.</p>
 *
 * <p>The placeholder {@link #upgrade} returns a completed future immediately —
 * vanilla execution continues through {@code ChunkStep.apply} unchanged.
 * This is intentional: at this FASE 2.2 micro-step we only need the registry to
 * know about NOISE so Cytoplasm can route NOISE work to the GPU lane in a
 * future FASE 2.3+ commit.</p>
 */
public final class VanillaNoiseStatus implements CytoplasmChunkStatus<VanillaNoiseStatus.NoiseContext> {

    /** Vanilla {@code ChunkStatus} ordinal for NOISE (post-BIOMES). */
    public static final int VANILLA_PRIORITY = 3;
    /** Phase name as logged by Cytoplasm. */
    public static final String PHASE_NAME = "NOISE";

    /**
     * Context passed to {@link #upgrade} for NOISE phase execution.
     *
     * <p>Vanilla's NOISE phase requires more parameters than BIOMES: the
     * {@code ChunkGenerator} instance, {@code NoiseGeneratorSettings},
     * {@code RandomState}, plus cell-height parameters. This context captures
     * just what we need to invoke vanilla's path; FASE 2.3+ will populate
     * these from the actual {@code ChunkStep.apply} call site.</p>
     */
    public static final class NoiseContext {
        public final ChunkAccess chunk;
        public final Object chunkGenerator;     // net.minecraft.world.gen.chunk.ChunkGenerator
        public final Object noiseSettings;       // net.minecraft.world.gen.NoiseGeneratorSettings
        public final Object randomState;          // net.minecraft.world.gen.RandomState
        public final int minimumCellY;
        public final int cellHeight;
        public final int minimumY;

        public NoiseContext(ChunkAccess chunk, Object chunkGenerator, Object noiseSettings,
                            Object randomState, int minimumCellY, int cellHeight, int minimumY) {
            this.chunk = chunk;
            this.chunkGenerator = chunkGenerator;
            this.noiseSettings = noiseSettings;
            this.randomState = randomState;
            this.minimumCellY = minimumCellY;
            this.cellHeight = cellHeight;
            this.minimumY = minimumY;
        }
    }

    /** Singleton instance — one per engine bridge. */
    public static final VanillaNoiseStatus INSTANCE = new VanillaNoiseStatus();

    private VanillaNoiseStatus() {
    }

    @Override
    public String name() {
        return PHASE_NAME;
    }

    @Override
    public int vanillaPriority() {
        return VANILLA_PRIORITY;
    }

    @Override
    public AsyncTask.Lane preferredLane() {
        // GPU lane: NOISE is embarrassingly parallel (per-cell density sampling
        // has no neighbour dependency). FastNoise bypass routes these to GPU
        // compute kernels when the W-GPU module is loaded.
        return AsyncTask.Lane.GPU;
    }

    @Override
    public boolean isParallelizable() {
        return true;
    }

    @Override
    public Set<String> dependsOn() {
        // Vanilla order: STRUCTURE_STARTS -> BIOMES -> NOISE.
        // NOISE depends on BIOMES because the biome blend function uses
        // per-cell biome IDs to weight the noise sampling (climatic regions).
        return Set.of("STRUCTURE_STARTS", "BIOMES");
    }

    @Override
    public TicketType ticketTypeForDependencies() {
        return TicketType.DEPENDENCY;
    }

    @Override
    public CompletableFuture<Void> upgrade(NoiseContext ctx, Cancellable cancellable) {
        // FASE 2.2.7 placeholder: NOISE upgrade is metadata-only.
        // Future FASE 2.3+ wires the actual upgrade via AsyncScheduler with
        // the full vanilla noise computation:
        //   - chunkGenerator.populateNoise(noiseSettings, randomState, blender,
        //     structureAccessor, chunk)
        //   - or FastNoise bypass when available (mixin redirects transparently)
        //
        // At FASE 2.2.7 we return a completed future immediately so the
        // registry entry is non-blocking. Telemetry still works (Cytoplasm
        // counts the upgrade call as a no-op success).
        if (cancellable != null && cancellable.isCancelled()) {
            return CompletableFuture.failedFuture(
                    new CancellationException("NOISE upgrade cancelled (FASE 2.2.7 placeholder)"));
        }
        if (ctx != null && ctx.chunk != null && ctx.chunkGenerator != null) {
            // Best-effort: try the FastNoise bypass via reflection so the
            // FASE 2.3+ integration doesn't have to retrofit the call site.
            // If reflection fails (FastNoise not on classpath, or signature
            // drift), we still return success — vanilla continues via its
            // own ChunkStep.apply path unchanged.
            tryFastNoiseBypass(ctx);
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Best-effort FastNoise bypass invocation via reflection. Looks up
     * {@code FastWorldgen.populateNoise(ChunkNoiseSampler, BlockState,
     * Chunk, int, int, FastChunkSection[], int)} on the FastNoise classpath
     * and calls it with reflection-resolved parameters. If the lookup fails
     * (FastNoise not installed, signature drift, etc.) the method returns
     * silently — vanilla execution continues via ChunkStep as normal.
     */
    private static void tryFastNoiseBypass(NoiseContext ctx) {
        try {
            Class<?> fastWorldgen = Class.forName(
                    "org.codeberg.zenxarch.fastnoise.noise.FastWorldgen");
            Class<?> chunkNoiseSampler = Class.forName(
                    "net.minecraft.world.gen.chunk.ChunkNoiseSampler");
            Class<?> blockState = Class.forName("net.minecraft.world.level.block.state.BlockState");
            Class<?> fastChunkSection = Class.forName(
                    "org.codeberg.zenxarch.fastnoise.noise.FastChunkSection");
            Method populateNoise = fastWorldgen.getMethod("populateNoise",
                    chunkNoiseSampler, blockState, ctx.chunk.getClass(), int.class, int.class,
                    fastChunkSection, int.class);
            populateNoise.invoke(null, /* sampler= */ null, /* defaultState= */ null,
                    ctx.chunk, ctx.minimumCellY, ctx.cellHeight, /* fastSections= */ null,
                    ctx.minimumY);
        } catch (Throwable ignored) {
            // FastNoise not on classpath OR reflection signature drift.
            // Vanilla execution continues via ChunkStep.apply unchanged.
        }
    }

    /**
     * FASE 2.3.x — factory method that extracts the noise context from the
     * vanilla {@code WorldGenContext} via reflection. The WorldGenContext holds
     * the ChunkGenerator and RandomState; we also extract cell-height params
     * from the chunk or noise settings.
     *
     * <p>Returns {@code null} if any required field is missing (best-effort).</p>
     */
    public static NoiseContext fromWorldGenContext(ChunkAccess chunk, Object worldGenContext) {
        if (chunk == null || worldGenContext == null) {
            return null;
        }
        Object chunkGenerator = null;
        Object noiseSettings = null;
        Object randomState = null;
        try {
            Class<?> wgcClass = worldGenContext.getClass();
            for (java.lang.reflect.Field f : wgcClass.getDeclaredFields()) {
                f.setAccessible(true);
                Object v = f.get(worldGenContext);
                if (v == null) continue;
                String name = f.getType().getSimpleName();
                if (chunkGenerator == null && (name.contains("Generator") || name.contains("ChunkGen"))) {
                    chunkGenerator = v;
                } else if (randomState == null && name.contains("RandomState")) {
                    randomState = v;
                } else if (noiseSettings == null && name.contains("NoiseSettings")) {
                    noiseSettings = v;
                }
            }
            // Extract cell-height params from the noise settings via reflection.
            // NoiseGeneratorSettings holds height-related fields (minCellY, cellHeight, minY).
            if (noiseSettings != null) {
                int minCellY = 0, cellHeight = 4, minY = -64;
                try {
                    Class<?> nsClass = noiseSettings.getClass();
                    // Try common field names for height params.
                    for (java.lang.reflect.Field f : nsClass.getDeclaredFields()) {
                        f.setAccessible(true);
                        String fname = f.getName().toLowerCase();
                        if (fname.contains("min") && fname.contains("y") && f.getType() == int.class) {
                            minCellY = f.getInt(noiseSettings);
                        } else if (fname.contains("height") && f.getType() == int.class) {
                            cellHeight = f.getInt(noiseSettings);
                        } else if (fname.contains("min") && !fname.contains("cell") && f.getType() == int.class) {
                            minY = f.getInt(noiseSettings);
                        }
                    }
                } catch (Throwable ignored) {
                    // Use defaults
                }
                return new NoiseContext(chunk, chunkGenerator, noiseSettings, randomState,
                        minCellY, cellHeight, minY);
            }
        } catch (Throwable t) {
            // Best-effort: reflection failures degrade to null context, which
            // the upgrade() method handles gracefully (no-op).
        }
        return null;
    }
}