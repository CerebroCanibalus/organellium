// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.chunk.status.WorldGenContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.impl.server.BatchingNoiseScheduler;
import team.visceral.organellium.impl.server.WorldgenBatcher;
import team.visceral.organellium.impl.server.WorldgenPhaseOffloader;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * W2 threading + W-Batching — desvía fases worldgen del hilo {@code "worldgen"}.
 *
 * <p><b>Routing</b>:
 * <ul>
 *   <li>NOISE → BatchingNoiseScheduler (si habilitado, batching 2×2)</li>
 *   <li>SURFACE/CARVERS → WorldgenBatcher (si habilitado, batching general)</li>
 *   <li>FEATURES → excluido siempre (inseguro — mods escriben a vecinos)</li>
 *   <li>Fallback → WorldgenPhaseOffloader.offload() (1 chunk a la vez)</li>
 * </ul>
 *
 * <p>El future incompleto hace que {@code runUntilWait()} retorne y que
 * {@code runGenerationTask} reprograme la continuación al completar.</p>
 */
@Mixin(ChunkStep.class)
public abstract class ChunkStepOffloadMixin {

    @Inject(method = "apply", at = @At("HEAD"), cancellable = true)
    private void organellium$offloadPhase(WorldGenContext context, StaticCache2D<GenerationChunkHolder> region,
                                          ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        try {
            WorldgenPhaseOffloader offloader = WorldgenPhaseOffloader.getInstance();
            String phase = normalize(((ChunkStep) (Object) this).targetStatus());

            // NOISE → BatchingNoiseScheduler (acumula chunks alineados 2×2).
            if (phase.equals("noise") && BatchingNoiseScheduler.enabled()) {
                if (offloader.isOnPoolWorker()) return; // guard anti-recursión pool
                if (BatchingNoiseScheduler.isRecursing()) return; // guard anti-recursión batch
                int chunkX = chunk.getPos().x;
                int chunkZ = chunk.getPos().z;
                final ChunkStep self = (ChunkStep) (Object) this;
                cir.setReturnValue(BatchingNoiseScheduler.submitNoise(
                        chunk, chunkX, chunkZ,
                        () -> self.apply(context, region, chunk)));
                return;
            }

            // SURFACE/CARVERS → WorldgenBatcher (batching general).
            if (offloader.enabledFor(phase) && WorldgenBatcher.ENABLED) {
                if (offloader.isOnPoolWorker()) return;
                final ChunkStep self = (ChunkStep) (Object) this;
                cir.setReturnValue(WorldgenBatcher.getInstance().submit(
                        phase, chunk,
                        () -> self.apply(context, region, chunk)));
                return;
            }

            // Fases offloaded sin batching → pool propio (1 chunk a la vez).
            if (!offloader.enabledFor(phase)) return;
            if (offloader.isOnPoolWorker()) return;

            final ChunkStep self = (ChunkStep) (Object) this;
            cir.setReturnValue(offloader.offload(phase, () -> self.apply(context, region, chunk)));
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
