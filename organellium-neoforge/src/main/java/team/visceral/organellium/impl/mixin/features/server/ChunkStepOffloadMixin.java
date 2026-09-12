// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.8.B
//
// FASE 2.8.B — Chunk-level lock + Cytoplasm-driven parallel worldgen.
//
// Innovation vs FASE 2.3/2.7 previous approaches:
// - FASE 2.3 racing (PhaseRouter): vanilla executes + Cytoplasm races on it.
//   Duplicate work. Zero speedup. Pure overhead (+8%).
// - FASE 2.7 simple offload (WorldgenPhaseOffloader): vanilla execution moved
//   to thread pool but NO chunk-level coordination. Different chunks execute
//   freely but the SAME chunk can be raced by multiple workers (race).
// - FASE 2.8.B (this): vanilla execution moved to Cytoplasm workers via the
//   existing offload mixin, plus per-chunk StampedLock acquired BEFORE the
//   worker enters the critical section.
//
// Pattern:
// 1. Mixin HEAD cancellable on ChunkStep.apply (motor.enabled gates the path).
// 2. If phase is parallelizable, submit vanilla work to Cytoplasm worker pool.
// 3. Worker acquires per-chunk StampedLock write lock.
// 4. Worker invokes task.doWork() which mutates the chunk.
// 5. Worker releases lock when done; vanilla's CompletableFuture completes.
//
// Workers on DIFFERENT chunks never block. Workers on SAME chunk serialize.

package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.engine.scheduler.ChunkPosition;
import team.visceral.organellium.impl.server.BatchingPhaseScheduler;
import team.visceral.organellium.impl.server.ChunkStepContextRegistry;
import team.visceral.organellium.impl.server.EngineConfig;
import team.visceral.organellium.impl.server.OrganelliumEngineBridge;
import team.visceral.organellium.impl.server.PendingPhaseFutures;
import team.visceral.organellium.impl.server.WorldgenBatcher;
import team.visceral.organellium.impl.server.WorldgenPhaseOffloader;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;

/**
 * FASE 2.8.B — Cytoplasm-driven parallel worldgen via StampedLock per chunk.
 */
@Mixin(ChunkStep.class)
public abstract class ChunkStepOffloadMixin {

    /**
     * Set of phases safe to parallelize (no cross-chunk mutation).
     */
    @Unique
    private static final Set<String> PARALLELIZABLE_PHASES = Set.of(
            "BIOMES", "NOISE", "SURFACE", "CARVERS"
            // FEATURES excluded: mods write to neighbor chunks during feature
            // placement. Would race with parallel neighbors.
    );

    /** Counter: how many chunks we parallelized. */
    @Unique
    private static final LongAdder PARALLELIZED_CHUNKS = new LongAdder();

    @Inject(method = "apply", at = @At("HEAD"), cancellable = true)
    private void organellium$offloadPhase(WorldGenContext context, StaticCache2D<GenerationChunkHolder> region,
                                          ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        try {
            if (!EngineConfig.motorEnabled()) {
                return; // vanilla mode (default off in production)
            }
            WorldgenPhaseOffloader offloader = WorldgenPhaseOffloader.getInstance();
            String phase = normalize(((ChunkStep) (Object) this).targetStatus());

            // Extract chunk coords once (shared by batching + single-chunk offload).
            int chunkX = chunk.getPos().x;
            int chunkZ = chunk.getPos().z;

            // Only parallelize "safe" phases (no cross-chunk mutation).
            if (!PARALLELIZABLE_PHASES.contains(phase.toUpperCase(Locale.ROOT))) {
                return;
            }
            // Anti-recursion: when work submitted to pool re-invokes apply().
            // offloader guard covers the simple-offload + scheduler-driven paths
            // (both run on the WorldgenPhaseOffloader pool). BatchingPhaseScheduler
            // guard covers the multi-chunk batching path (same pool, different flag).
            if (offloader.isOnPoolWorker()) return;
            if (BatchingPhaseScheduler.isRecursing()) return;

            // FASE 2.9.B — scheduler-driven path (INVERSION DE CONTROL).
            // Registra la fase individual en el ChunkScheduler y devuelve un
            // future que el OrganelliumChunkTaskDriver completa. Vanilla NO
            // ejecuta la fase: solo espera el future.
            if (EngineConfig.schedulerDriven()) {
                ChunkStepContextRegistry.getInstance().capture(
                        context, (ChunkStep) (Object) this, region, chunk);
                String upperPhase = phase.toUpperCase(Locale.ROOT);
                ChunkPosition cp = new ChunkPosition(chunkX, chunkZ);
                int priority = Math.abs(chunkX) + Math.abs(chunkZ);
                OrganelliumEngineBridge.getInstance().scheduler()
                        .registerPhase(cp, upperPhase, priority);
                CompletableFuture<ChunkAccess> pending =
                        PendingPhaseFutures.getInstance().register(chunkX, chunkZ, upperPhase);
                cir.setReturnValue(pending);
                PARALLELIZED_CHUNKS.increment();
                return;
            }

            // Multi-chunk batching: BIOMES, NOISE, SURFACE, CARVERS all use the
            // generic BatchingPhaseScheduler (2x2 grid, 4 chunks per batch).
            // Aligned chunks batch in groups of 4; misaligned fall through to
            // single-chunk offload below.
            if (BatchingPhaseScheduler.enabled()
                    && BatchingPhaseScheduler.isAligned(chunkX, chunkZ)) {
                final ChunkStep self = (ChunkStep) (Object) this;
                CompletableFuture<ChunkAccess> batched = switch (phase) {
                    case "noise"    -> BatchingPhaseScheduler.submitNoise(chunk, chunkX, chunkZ,
                            () -> self.apply(context, region, chunk));
                    case "biomes"   -> BatchingPhaseScheduler.submitBiomes(chunk, chunkX, chunkZ,
                            () -> self.apply(context, region, chunk));
                    case "surface"  -> BatchingPhaseScheduler.submitSurface(chunk, chunkX, chunkZ,
                            () -> self.apply(context, region, chunk));
                    case "carvers"  -> BatchingPhaseScheduler.submitCarvers(chunk, chunkX, chunkZ,
                            () -> self.apply(context, region, chunk));
                    default -> null;
                };
                if (batched != null) {
                    cir.setReturnValue(batched);
                    PARALLELIZED_CHUNKS.increment();
                    return;
                }
            }

            // SURFACE/CARVERS → WorldgenBatcher (batching general).
            if ((phase.equals("surface") || phase.equals("carvers")) && WorldgenBatcher.ENABLED) {
                final ChunkStep self = (ChunkStep) (Object) this;
                cir.setReturnValue(WorldgenBatcher.getInstance().submit(
                        phase, chunk,
                        () -> self.apply(context, region, chunk)));
                PARALLELIZED_CHUNKS.increment();
                return;
            }

            // BIOMES + fallback → WorldgenPhaseOffloader (1 chunk a la vez).
            final ChunkStep self = (ChunkStep) (Object) this;
            cir.setReturnValue(offloader.offload(phase, () -> self.apply(context, region, chunk)));
            PARALLELIZED_CHUNKS.increment();
        } catch (Throwable t) {
            org.slf4j.LoggerFactory.getLogger("Organellium/Threading")
                    .error("[Threading] offload fallo — cayendo a vanilla para esta fase", t);
        }
    }

    private static String normalize(net.minecraft.world.level.chunk.status.ChunkStatus status) {
        String raw = status.getName();
        int colon = raw.indexOf(':');
        return (colon >= 0 ? raw.substring(colon + 1) : raw).toLowerCase(Locale.ROOT);
    }
}
