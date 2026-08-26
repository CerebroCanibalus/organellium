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
import team.visceral.organellium.impl.server.WorldgenPhaseOffloader;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * W2 threading — desvía fases worldgen síncronas del hilo {@code "worldgen"}
 * al pool propio (patrón C2ME: paralelizar ENTRE chunks).
 *
 * <p>Mecánica: {@code ChunkStep.apply} corre en el hilo worldgen serial. Este
 * mixin cancelable intercepta HEAD; si la fase está habilitada y NO somos ya un
 * worker nuestro, devuelve un future que re-ejecuta {@code apply} en el pool.
 * La re-invocación pasa el guard anti-recursión ({@code isOnPoolWorker()}) y
 * ejecuta el cuerpo original en el worker. El hilo worldgen queda libre para
 * procesar el siguiente chunk → paralelismo real entre chunks.</p>
 *
 * <p>El future incompleto hace que {@code runUntilWait()} retorne y que
 * {@code runGenerationTask} reprograme la continuación al completar — EXACTAMENTE
 * el patrón que vanilla ya usa para NOISE/BIOMES vía supplyAsync.</p>
 *
 * <p>Default ON para surface+carvers (decisión General 2026-08-22). Kill switch:
 * {@code -Dorganellium.threading.phases=off}. FEATURES excluido siempre.</p>
 */
// [DELTA] — plan v3 W2: threading core (mixin desvío de fases).
@Mixin(ChunkStep.class)
public abstract class ChunkStepOffloadMixin {

    @Inject(method = "apply", at = @At("HEAD"), cancellable = true)
    private void organellium$offloadPhase(WorldGenContext context, StaticCache2D<GenerationChunkHolder> region,
                                          ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> cir) {
        try {
            WorldgenPhaseOffloader offloader = WorldgenPhaseOffloader.getInstance();
            String phase = normalize(((ChunkStep) (Object) this).targetStatus());

            // WG-G: NOISE phase → BatchingNoiseScheduler (acumula chunks alineados 2×2).
            if (phase.equals("noise") && team.visceral.organellium.impl.server.BatchingNoiseScheduler.enabled()) {
                if (offloader.isOnPoolWorker()) return; // guard anti-recursión pool
                if (team.visceral.organellium.impl.server.BatchingNoiseScheduler.isRecursing()) return; // guard anti-recursión batch
                int chunkX = chunk.getPos().x;
                int chunkZ = chunk.getPos().z;
                final ChunkStep self = (ChunkStep) (Object) this;
                cir.setReturnValue(team.visceral.organellium.impl.server.BatchingNoiseScheduler.submitNoise(
                        chunk, chunkX, chunkZ,
                        () -> self.apply(context, region, chunk)));
                return;
            }

            // Fases offloaded (surface, carvers) → pool propio.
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
