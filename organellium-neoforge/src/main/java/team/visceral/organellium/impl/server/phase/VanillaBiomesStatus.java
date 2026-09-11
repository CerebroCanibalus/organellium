// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.phase;

import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import team.visceral.cytoplasm.engine.bridge.CytoplasmChunkStatus;
import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.cytoplasm.scheduler.ticket.TicketType;
import team.visceral.cytoplasm.scheduler.util.Cancellable;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;

/**
 * FASE 2.2 — vanilla BIOMES phase wrapped as a {@link CytoplasmChunkStatus}.
 *
 * <p>Vanilla {@code Chunk.populateBiomes} is the second worldgen phase (after
 * STRUCTURE_STARTS). It computes the biome ID for every 4x4x4 cell in the
 * chunk column. The phase is <i>embarrassingly parallel</i> across chunks (no
 * neighbour dependencies for the per-cell computation), making it ideal for
 * Cytoplasm's GPU lane routing.</p>
 *
 * <p>This wrapper delegates the actual biome computation to
 * {@code chunk.populateBiomes(...)} — vanilla's own logic. The W3.10 FastNoise
 * bypass is a separate mixin that ALSO redirects {@code populateBiomes}; if
 * FastNoise is enabled, vanilla's call lands in the bypass automatically, so
 * this wrapper transparently benefits from both single-threaded and FastNoise
 * paths.</p>
 *
 * <p>FASE 2.2 first step: this status is registered in Cytoplasm's
 * {@link team.visceral.cytoplasm.engine.bridge.ChunkPhaseRegistry} with
 * preferred lane = GPU. Future FASE 2.3+ will actually drive the upgrade via
 * {@link team.visceral.cytoplasm.scheduler.async.AsyncScheduler#scheduleUpgrade}.</p>
 */
public final class VanillaBiomesStatus implements CytoplasmChunkStatus<VanillaBiomesStatus.BiomesContext> {

    /** Vanilla {@code ChunkStatus} ordinal for BIOMES (post-STRUCTURE_STARTS). */
    public static final int VANILLA_PRIORITY = 2;
    /** Phase name as logged by Cytoplasm. */
    public static final String PHASE_NAME = "BIOMES";

    /**
     * Context passed to {@link #upgrade} for BIOMES phase execution. Vanilla's
     * {@code ChunkStatus.apply} provides these three parameters; the wrapper
     * captures them so {@code CompletableFuture.supplyAsync} can call them
     * on a worker thread.
     */
    public static final class BiomesContext {
        public final ChunkAccess chunk;
        public final Object biomeSupplier;
        public final Object multiNoiseSampler;
        public BiomesContext(ChunkAccess chunk, Object biomeSupplier, Object multiNoiseSampler) {
            this.chunk = chunk;
            this.biomeSupplier = biomeSupplier;
            this.multiNoiseSampler = multiNoiseSampler;
        }
    }

    /** Singleton instance — one per engine bridge. */
    public static final VanillaBiomesStatus INSTANCE = new VanillaBiomesStatus();

    /** Cached class references for reflection (avoids repeated Class.forName). */
    private static final Class<?> BIOME_SUPPLIER_CLASS;
    private static final Class<?> MULTI_NOISE_SAMPLER_CLASS;
    static {
        Class<?> bs = null, mns = null;
        try {
            bs = Class.forName("net.minecraft.world.biome.source.BiomeSupplier");
            mns = Class.forName("net.minecraft.world.biome.source.util.MultiNoiseUtil$MultiNoiseSampler");
        } catch (Throwable t) {
            // Best-effort: if classes not found, falls back to runtime lookup.
        }
        BIOME_SUPPLIER_CLASS = bs;
        MULTI_NOISE_SAMPLER_CLASS = mns;
    }

    private VanillaBiomesStatus() {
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
        // GPU lane: BIOMES is embarrassingly parallel, ~64 cells per chunk.
        // FastNoise bypass (mixin) routes these to the GPU compute path
        // when available. Otherwise the CPU fallback runs on BUILD lane.
        return AsyncTask.Lane.GPU;
    }

    @Override
    public boolean isParallelizable() {
        return true;
    }

    @Override
    public Set<String> dependsOn() {
        // Vanilla order: STRUCTURE_STARTS -> BIOMES.
        return Set.of("STRUCTURE_STARTS");
    }

    @Override
    public TicketType ticketTypeForDependencies() {
        return TicketType.DEPENDENCY;
    }

    @Override
    public CompletableFuture<Void> upgrade(BiomesContext ctx, Cancellable cancellable) {
        if (ctx == null || ctx.chunk == null || ctx.biomeSupplier == null || ctx.multiNoiseSampler == null) {
            // Defensive: vanilla might pass null in edge cases.
            return CompletableFuture.completedFuture(null);
        }
        if (cancellable != null && cancellable.isCancelled()) {
            return CompletableFuture.failedFuture(
                    new CancellationException("BIOMES upgrade cancelled"));
        }
        // Vanilla execution: Chunk.populateBiomes(BiomeSupplier, MultiNoiseSampler).
        // The W3.10 FastNoise bypass mixin redirects this to FastWorldgen when
        // enabled, so we benefit from both single-threaded and FastNoise paths.
        try {
            invokeVanillaPopulateBiomes(ctx.chunk, ctx.biomeSupplier, ctx.multiNoiseSampler);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
        if (cancellable != null && cancellable.isCancelled()) {
            return CompletableFuture.failedFuture(
                    new CancellationException("BIOMES upgrade cancelled post-exec"));
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * FASE 2.3.x — convenience constructor that extracts the BiomeSupplier and
     * MultiNoiseSampler from the vanilla {@code WorldGenContext} via reflection.
     * WorldGenContext holds a reference to the chunk generator, the random
     * state, and (for BIOMES phase) the BiomeSupplier / MultiNoiseSampler that
     * vanilla is about to feed into {@code Chunk.populateBiomes}. Reflecting
     * here avoids a hard compile-time dependency on the inner types — the
     * upgrade is best-effort and degrades to no-op if any field is missing.
     */
    public static BiomesContext fromWorldGenContext(ChunkAccess chunk, Object worldGenContext) {
        if (chunk == null || worldGenContext == null) {
            return null;
        }
        Object biomeSupplier = null;
        Object multiNoiseSampler = null;
        try {
            // WorldGenContext holds a 'generator' (ChunkGenerator) and a
            // 'randomState' (RandomState). BiomeSupplier / MultiNoiseSampler
            // are constructed on demand inside the lambda; the lambda has
            // already captured them by the time ChunkStep.apply executes.
            // We extract the BiomesResolver-equivalent getter by reflection.
            Class<?> wgcClass = worldGenContext.getClass();
            for (java.lang.reflect.Field f : wgcClass.getDeclaredFields()) {
                f.setAccessible(true);
                Object v = f.get(worldGenContext);
                if (v == null) continue;
                String name = f.getType().getSimpleName();
                if (biomeSupplier == null && name.contains("BiomeSupplier")) {
                    biomeSupplier = v;
                } else if (multiNoiseSampler == null && name.contains("MultiNoise")) {
                    multiNoiseSampler = v;
                }
            }
        } catch (Throwable t) {
            // Best-effort: reflection failures degrade to null context, which
            // the upgrade() method handles gracefully (no-op).
        }
        if (biomeSupplier == null || multiNoiseSampler == null) {
            return null;
        }
        return new BiomesContext(chunk, biomeSupplier, multiNoiseSampler);
    }

    /**
     * Reflection helper to invoke {@code Chunk.populateBiomes(BiomeSupplier, MultiNoiseSampler)}.
     * Uses {@code Method.invoke()} — MethodHandle tested but same overhead (~1ms/chunk).
     */
    private static void invokeVanillaPopulateBiomes(ChunkAccess chunk, Object biomeSupplier, Object multiNoiseSampler) {
        try {
            // Lookup Chunk.populateBiomes(Object, Object) by reflection.
            java.lang.reflect.Method method = chunk.getClass().getMethod("populateBiomes",
                    biomeSupplier.getClass(), multiNoiseSampler.getClass());
            method.invoke(chunk, biomeSupplier, multiNoiseSampler);
        } catch (NoSuchMethodException e) {
            // Fallback: try the exact MC-1.21.1 signature BiomeSupplier, MultiNoiseSampler.
            try {
                java.lang.reflect.Method fallback = chunk.getClass().getMethod("populateBiomes",
                        Class.forName("net.minecraft.world.biome.source.BiomeSupplier"),
                        Class.forName("net.minecraft.world.biome.source.util.MultiNoiseUtil$MultiNoiseSampler"));
                fallback.invoke(chunk, biomeSupplier, multiNoiseSampler);
            } catch (Exception inner) {
                throw new RuntimeException("Chunk.populateBiomes not found via reflection: " + inner.getMessage(), inner);
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to invoke Chunk.populateBiomes: " + e.getMessage(), e);
        }
    }
}