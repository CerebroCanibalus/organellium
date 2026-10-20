// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.cytoplasm.engine.bridge.ChunkSystem;
import team.visceral.cytoplasm.scheduler.async.AsyncScheduler;
import team.visceral.organellium.engine.scheduler.ChunkPosition;
import team.visceral.organellium.worldgen.OrganelliumEngineBridge;
import team.visceral.organellium.worldgen.PhaseRouter;
import team.visceral.organellium.worldgen.VanillaChunkSystemImpl;

import java.util.List;
import java.util.Set;

/**
 * Feeds the Organellium Engine scheduler with real chunks (F8, bridge fase 1).
 *
 * <p>Hooks {@link ChunkMap#scheduleGenerationTask} — called when vanilla schedules
 * a chunk for generation. The bridge registers the chunk in its DAG (12 phases)
 * and tracks scheduling for telemetry. Deliberately a no-op when the engine bridge
 * is disabled; does NOT replace or alter vanilla execution (observa + mide, patrón
 * F7).</p>
 *
 * <p><b>FASE 2.1</b>: also forwards the candidate chunk set to the Cytoplasm
 * {@link ChunkSystem} so it can record what order Cytoplasm would choose.
 * Vanilla still executes in its own order; the recorded order is used for
 * telemetry and FASE 2.2+ active scheduling.</p>
 *
 * <p><b>FASE 2.2.X</b>: also hands the upgrade request to {@link PhaseRouter},
 * which records it in {@code ChunkPhaseRegistry.markSeen} and (when
 * {@code -Dorganellium.cyt.gpuRouting=true} is set) submits it in parallel to
 * the Cytoplasm {@link AsyncScheduler} for GPU-lane execution. Vanilla
 * execution remains the source of truth — Cytoplasm's result is currently
 * telemetry-only.</p>
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapSchedulingMixin {

    @Inject(method = "scheduleGenerationTask",
            at = @At("HEAD"), cancellable = false)
    private void organellium$onChunkScheduled(ChunkStatus status, ChunkPos pos,
                                              CallbackInfoReturnable<ChunkGenerationTask> cir) {
        // [DELTA] 2026-10-20: el "request" de la sonda server-side NO va aqui.
        // `scheduleGenerationTask` se llama UNA VEZ POR CAPA (al generar un chunk, vanilla
        // programa el status SS de un cuadrado de radio 8 = 289 chunks) => anclar la latencia
        // ahi mezclaba poblaciones y la Ley de Little daba DESCUADRE (medido: vuelo=241 vs L=27).
        // El ancla correcta es `GenerationChunkHolder.scheduleChunkGenerationTask` con status
        // FULL (una vez por chunk pedido) => ver `MixinGenerationChunkHolderPipeline`.

        OrganelliumEngineBridge bridge = OrganelliumEngineBridge.getInstance();
        if (!bridge.isEnabled()) {
            return;
        }
        bridge.onChunkScheduled(pos.x, pos.z);

        // FASE 2.1: forward to the Cytoplasm ChunkSystem for telemetry.
        // Vanilla continues to schedule in its own order; the recorded order
        // is exposed via /organellium engine status.
        ChunkSystem<ChunkPosition> system = bridge.chunkSystem();
        ChunkPosition cp = new ChunkPosition(pos.x, pos.z);
        if (system != null) {
            int vanillaPriority = status.getIndex(); // numeric priority from MC
            system.onBeforeSchedule(cp,
                    VanillaChunkSystemImpl.mapVanillaPriority(vanillaPriority),
                    System.nanoTime());
            // Record the order Cytoplasm WOULD choose (single-candidate case here
            // since vanilla passes one chunk at a time at the per-call level;
            // batch ordering happens in FASE 2.2+ region partitioning).
            List<ChunkPosition> order = system.orderChunks(
                    Set.of(cp),
                    VanillaChunkSystemImpl.mapVanillaPriority(vanillaPriority),
                    1);
            // No-op: order is recorded by Cytoplasm for telemetry; vanilla
            // continues with its own execution path below.
        }

        // FASE 2.2.X: route the phase upgrade to Cytoplasm's AsyncScheduler
        // (parallel with vanilla; telemetry-only by default, GPU-racing when
        // the cyt.gpuRouting flag is on). Vanilla execution is never altered.
        PhaseRouter.getInstance().onPhaseUpgradeRequested(
                status, cp, bridge.asyncScheduler());
    }
}
