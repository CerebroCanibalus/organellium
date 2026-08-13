package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.OrganelliumEngineBridge;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * Engine F8, fase 2 — parallel worker execution of worker-safe worldgen phases.
 *
 * <p>Hooks {@link ChunkStep#apply} — the per-phase entry point that vanilla
 * calls (from the server thread) for every chunk status. For phases configured
 * as worker-safe ({@code engine.parallelPhases}, default
 * {@code biomes,structure_references}) the phase is handed to the engine worker
 * pool via {@link OrganelliumEngineBridge#executePhaseAsync}. The returned
 * future is the SAME one vanilla would wait on — vanilla's subsequent
 * {@code .handle(...)} runs on the worker thread and updates the holder through
 * its thread-safe atomics, so vanilla does not notice the difference.</p>
 *
 * <p>Only phases in the allow-list are diverted; surface/features/light stay on
 * the server thread (they touch the shared {@code WorldGenContext} in ways we
 * have not verified with data). Deliberately a no-op when the engine bridge is
 * disabled or the worker pool is not started.</p>
 */
// [DELTA] — F8: desvío de fases worker-safe al pool del engine (fase 2).
@Mixin(ChunkStep.class)
public abstract class ChunkStepEngineMixin {

    @Shadow
    public abstract ChunkStatus targetStatus();

    @Inject(method = "apply", at = @At("HEAD"), cancellable = true)
    private void organellium$maybeParallelize(WorldGenContext context,
                                              StaticCache2D<GenerationChunkHolder> region,
                                              ChunkAccess chunk,
                                              CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        OrganelliumEngineBridge bridge = OrganelliumEngineBridge.getInstance();
        if (!bridge.isEnabled()) {
            return;
        }
        String raw = this.targetStatus().getName();
        int colon = raw.indexOf(':');
        String phase = (colon >= 0 ? raw.substring(colon + 1) : raw).toUpperCase(Locale.ROOT);
        if (!bridge.shouldParallelize(phase)) {
            return;
        }
        cir.setReturnValue(bridge.executePhaseAsync((ChunkStep) (Object) this, context, region, chunk));
    }
}
