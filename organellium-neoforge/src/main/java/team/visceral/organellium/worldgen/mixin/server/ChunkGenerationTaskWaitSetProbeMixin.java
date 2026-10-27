// [DELTA] (2026-10-27) Sonda del WAIT-SET (gate `organellium.probe.waitset`, default OFF,
// ⊘ A/B: es lectura pura; se enciende en UNA corrida y se lee el histograma).
// La campana de la noche: SS->SR = 15 s de espera con workers hambrientos, steal 0.33 %
// (no hay nada listo que robar) y scheduler dueño del orden NEUTRAL (el orden de cola ya no
// explica la espera). Lo unico que falta es la pregunta concreta: CUANDO un task se aparca,
// quien es cada blocker de su cuadrado y en que estado esta. Tres respuestas posibles y cada
// una manda un corte distinto:
//   PADRE_HECHO  = el vecino tiene la capa anterior hecha y NO la suya -> su paso esta LISTO
//                  para correr y nadie lo corre (agujero de despacho: promosion/lookahead).
//   EN_CAPAS     = el vecino ni siquiera tiene el padre -> cascada de ola (geometria).
//   NOHOLDER     = el vecino no existe (⊘ ticket: la espera la levanta la admision).
// Muestreo: 1 dump completo por cada 256 parks por capa, contadores acumulados siempre. (μ_μ)
package team.visceral.organellium.worldgen.mixin.server;

import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChunkGenerationTask.class)
public abstract class ChunkGenerationTaskWaitSetProbeMixin {

    @Unique
    private static final boolean PROBE = Boolean.getBoolean("organellium.probe.waitset");

    @Shadow
    @Final
    private ChunkPos pos;

    @Shadow
    @Final
    private StaticCache2D<GenerationChunkHolder> cache;

    @Shadow
    private ChunkStatus scheduledStatus;

    @Shadow
    public ChunkStatus targetStatus;

    @Shadow
    private boolean needsGeneration;

    @Unique
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    @Inject(method = "waitForScheduledLayer", at = @At("RETURN"))
    private void organellium$mirarWaitSet(
            CallbackInfoReturnable<CompletableFuture<?>> cir) {
        if (!PROBE || cir.getReturnValue() == null) {
            return;
        }
        ChunkStatus layer = this.scheduledStatus;
        if (layer == null) {
            return;
        }
        ChunkStatus parent = layer.getParent();
        int r;
        try {
            ChunkPyramid pyramid = this.needsGeneration
                    ? ChunkPyramid.GENERATION_PYRAMID : ChunkPyramid.LOADING_PYRAMID;
            r = pyramid.getStepTo(this.targetStatus).getAccumulatedRadiusOf(layer);
        } catch (RuntimeException e) {
            return;
        }
        int listo = 0, padreHecho = 0, enCapas = 0, noHolder = 0, sinPadre = 0;
        StringBuilder muestra = new StringBuilder();
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                GenerationChunkHolder h = this.cache.get(this.pos.x + dx, this.pos.z + dz);
                if (h == null) {
                    noHolder++;
                    continue;
                }
                if (h.getChunkIfPresentUnchecked(layer) != null) {
                    listo++;
                    continue;
                }
                if (parent != null && h.getChunkIfPresentUnchecked(parent) != null) {
                    padreHecho++;
                    if (muestra.length() < 200) {
                        muestra.append('[').append(this.pos.x + dx).append(',')
                                .append(this.pos.z + dz).append("=PH]");
                    }
                } else if (h.getPersistedStatus() == null) {
                    sinPadre++;
                } else {
                    enCapas++;
                    if (muestra.length() < 200) {
                        muestra.append('[').append(this.pos.x + dx).append(',')
                                .append(this.pos.z + dz).append('=')
                                .append(h.getPersistedStatus()).append(']');
                    }
                }
            }
        }
        long total = ++CONTADOR[layer.getIndex()];
        if (total % 256 == 1) {
            LOGGER.info("[waitset] {} en {} ({}): parks={} listo={}/{} PADRE_HECHO={} "
                            + "en_capas={} sin_padre={} noholder={} muestra={}",
                    layer, this.targetStatus, r, total, listo,
                    (2 * r + 1) * (2 * r + 1), padreHecho, enCapas, sinPadre, noHolder,
                    muestra);
        }
    }

    @Unique
    private static final long[] CONTADOR = new long[ChunkStatus.getStatusList().size()];
}
