// [DELTA] (2026-10-27) Sonda del WAIT-SET v2 (gate `organellium.probe.waitset`, default OFF,
// lectura pura). v1 probo que TODO park tiene blockers PADRE_HECHO (padre hecho, capa propia
// pendiente). Quedaba una ambiguedad y esta v2 la resuelve con dos datos nuevos por blocker:
//   EDAD          : desde la primera vez que lo vimos PADRE_HECHO. <1 tick = transitorio
//                   (ola causal normal); > 1 s = algo NO lo esta empujando.
//   TAREA-BLOQUEO : el estado del task propio del blocker (shadoweados cross-instance: los
//                   privados de ChunkGenerationTask son legibles desde un mixin de ESA clase).
//                   'sin-registro' = el blocker JAMAS corro un task (agujero de despacho puro:
//                   nadie lo camina hasta que otro centro pasee su cuadrado).
// Veredicto que produce: si los PADRE_HECHO viejos son 'sin-registro' -> la cura es dar tarea
// a los blockers (drive-on-visit desde el centro: scheduleGenerationTask + runUntilWait en el
// vecino, todo machinery vanilla, claims CAS lo serializan). Si son jovenes/transitorios ->
// la ola es causal y el wall es otro (metronomo/main-thread).
// Regla: corrida diagnostica unica; ⊘ A/B de tasa con la sonda. (μ_μ)
package team.visceral.organellium.worldgen.mixin.server;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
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

    /** tasks vistos (pos-long -> task): registro propio de la sonda. */
    @Unique
    private static final ConcurrentHashMap<Long, ChunkGenerationTask> VISTOS =
            new ConcurrentHashMap<>();

    /** por chunk-key: ejecuciones de su task, nanotime de la ultima y ultimo scheduledStatus. */
    @Unique
    private static final ConcurrentHashMap<Long, long[]> EJEC = new ConcurrentHashMap<>();
    @Unique
    private static final ConcurrentHashMap<Long, ChunkStatus> ULT_SCHED = new ConcurrentHashMap<>();

    /** primera vez que cada (chunk,capa) fue visto PADRE_HECHO (nanotime). */
    @Unique
    private static final ConcurrentHashMap<Long, Long> EDAD = new ConcurrentHashMap<>();

    @Unique
    private static final long[] CONTADOR = new long[64];

    @Inject(method = "runUntilWait", at = @At("HEAD"))
    private void organellium$registrarse(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        if (!PROBE) {
            return;
        }
        ChunkGenerationTask self = (ChunkGenerationTask) (Object) this;
        ChunkPos p = self.getCenter().getPos();
        long clave = ChunkPos.asLong(p.x, p.z);
        VISTOS.put(clave, self);
        // Mi PROPIO shadow field (legible desde mi instancia): con esto el dump del blocker
        // dice si su task CORRIA recientemente y en que capa, sin tocar privados cross-instance.
        long[] e = EJEC.computeIfAbsent(clave, k -> new long[2]);
        e[0]++;
        e[1] = System.nanoTime();
        if (this.scheduledStatus != null) {
            ULT_SCHED.put(clave, this.scheduledStatus);
        }
    }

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
        long now = System.nanoTime();
        int listo = 0, padreHecho = 0, enCapas = 0, noHolder = 0, sinPadre = 0;
        int sinRegistro = 0, tareaViva = 0;
        long edadMaxMs = 0, edadSumMs = 0;
        StringBuilder muestra = new StringBuilder();
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                int bx = this.pos.x + dx;
                int bz = this.pos.z + dz;
                GenerationChunkHolder h = this.cache.get(bx, bz);
                if (h == null) {
                    noHolder++;
                    continue;
                }
                if (h.getChunkIfPresentUnchecked(layer) != null) {
                    listo++;
                    continue;
                }
                long clave = ChunkPos.asLong(bx, bz);
                if (parent != null && h.getChunkIfPresentUnchecked(parent) != null) {
                    padreHecho++;
                    Long t0 = EDAD.putIfAbsent(clave, now);
                    long edadMs = (t0 == null) ? 0 : (now - t0) / 1_000_000L;
                    edadSumMs += edadMs;
                    if (edadMs > edadMaxMs) {
                        edadMaxMs = edadMs;
                    }
                    ChunkGenerationTask t = VISTOS.get(clave);
                    if (t == null) {
                        sinRegistro++;
                    } else {
                        tareaViva++;
                    }
                    if (muestra.length() < 220 && (edadMs > 1000 || t == null)) {
                        muestra.append('[').append(bx).append(',').append(bz)
                                .append("|edad=").append(edadMs).append("ms");
                        if (t == null) {
                            muestra.append("|sin-task");
                        } else {
                            long[] e = EJEC.get(clave);
                            ChunkStatus sc = ULT_SCHED.get(clave);
                            muestra.append("|ejec=").append(e == null ? 0 : e[0])
                                    .append("|ultima-hace=")
                                    .append(e == null ? -1 : (now - e[1]) / 1_000_000L)
                                    .append("ms|sched=").append(sc);
                        }
                        muestra.append(']');
                    }
                } else if (h.getPersistedStatus() == null) {
                    sinPadre++;
                } else {
                    enCapas++;
                }
            }
        }
        long total = ++CONTADOR[layer.getIndex()];
        if (total % 256 == 1) {
            LOGGER.info("[waitset] {} en {} ({}): parks={} listo={}/{} PADRE_HECHO={} "
                            + "edadMedia={}ms edadMax={}ms sin-task={} con-task={} en_capas={} "
                            + "sin_padre={} noholder={} muestra={}",
                    layer, this.targetStatus, r, total, listo,
                    (2 * r + 1) * (2 * r + 1), padreHecho,
                    padreHecho == 0 ? 0 : edadSumMs / padreHecho, edadMaxMs,
                    sinRegistro, tareaViva, enCapas, sinPadre, noHolder, muestra);
        }
    }
}
