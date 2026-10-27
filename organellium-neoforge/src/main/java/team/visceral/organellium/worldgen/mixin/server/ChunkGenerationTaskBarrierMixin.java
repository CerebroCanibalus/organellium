// [DELTA] Organellium (2026-10-18) - Module: neoforge
//
// RELAJACION DE LA BARRERA DE CAPA de ChunkGenerationTask.
//
// EL PROBLEMA (medido 2026-10-17/18, `PhaseGapStats` D/Q/I):
// `ChunkGenerationTask.scheduleLayer(S)` programa el status S para TODO el cuadrado de radio
// acumulado r(S) (SS: r=8 => 289 chunks) y `waitForScheduledLayer()` espera a la ULTIMA future
// pendiente de esa capa antes de pasar a S+1. Pero la capa S+1 solo necesita el status S para
// SU PROPIO cuadrado, de radio r(S+1) <= r(S). Medido (radio 14, motor+features.lock):
//
//   SALTO                       D mean_ms   radio de la capa
//   SS -> SR                      8568.0    8  (289 chunks)
//   BIOMES -> NOISE               1328.7    1  (9)
//   CARVERS -> FEATURES           1099.2    1  (9)
//   INITIALIZE_LIGHT -> LIGHT     1268.5    1  (9)
//   NOISE -> SURFACE               227.6    0
//   SURFACE -> CARVERS              11.7    0
//
// D = "fin de la fase N -> tarea lista" = la espera de la BARRERA. Las transiciones con radio 1
// suman ~3.7 s por chunk de espera INNECESARIA (el cuadrado entero se espera cuando alcanza con
// el cuadrado mas chico de la capa siguiente).
//
// LA RELAJACION (y por que es SEGURA): antes de esperar, se verifica si TODOS los chunks del
// cuadrado de la CAPA SIGUIENTE ya tienen el status actual. Si si -> devolver null (avanzar) sin
// esperar el resto del cuadrado grande. Nunca se adelanta mas de lo que la dependencia exige, asi
// que `ChunkMap.applyStep` NUNCA ve un "Parent chunk missing" (la unica forma de romper esto).
//
// LIFETIME: la capa FINAL no se relaja (`parent == targetStatus` -> vanilla), asi que el drenaje
// de las futures sobrantes ocurre antes de `releaseClaim()` y los 289 `generationRefCount` se
// sueltan recien cuando TODO lo programado termino (mismo contrato que vanilla).
//
// Flag: `organellium.barrier.relax` (default false) + senal [MixinGate].
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.concurrent.CompletableFuture;

@Mixin(ChunkGenerationTask.class)
public abstract class ChunkGenerationTaskBarrierMixin {

    @Unique
    private static final boolean ORG_RELAX = Boolean.getBoolean("organellium.barrier.relax");

    @Shadow
    @Final
    private ChunkPos pos;

    @Shadow
    @Final
    private StaticCache2D<GenerationChunkHolder> cache;

    @Shadow
    private ChunkStatus scheduledStatus;

    @Shadow
    @Final
    public ChunkStatus targetStatus;

    @Shadow
    private boolean needsGeneration;

    @Inject(method = "waitForScheduledLayer", at = @At("HEAD"), cancellable = true)
    private void organellium$relaxBarrier(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        if (!ORG_RELAX) {
            return;
        }
        INTENTOS.incrementAndGet();
        ChunkStatus parent = this.scheduledStatus;
        // Sin capa previa (EMPTY inicial) o capa FINAL (drenaje obligatorio): vanilla.
        if (parent == null || parent == this.targetStatus) {
            return;
        }
        List<ChunkStatus> statuses = ChunkStatus.getStatusList();
        int nextIdx = parent.getIndex() + 1;
        if (nextIdx >= statuses.size()) {
            return;
        }
        ChunkStatus next = statuses.get(nextIdx);
        // El radio de la capa SIGUIENTE para este target (misma cuenta que getRadiusForLayer).
        ChunkPyramid pyramid = this.needsGeneration
                ? ChunkPyramid.GENERATION_PYRAMID : ChunkPyramid.LOADING_PYRAMID;
        ChunkStep step = pyramid.getStepTo(this.targetStatus);
        // FIX F1b.21: la dependencia es ACUMULADA, no solo el padre.
        //
        // La version 1 chequeaba SOLO el padre dentro del cuadrado de `next`. Eso SUB-VERIFICA: el
        // requerimiento real son 11 anillos (lo midio el propio ChunkStepGraph: dos derivaciones a
        // mano dieron 8 y despues 9 contra un real de 11), y por eso crasheaba con
        // "Requested chunk unavailable during world generation".
        //
        // Correcto: para cada status s <= next, el cuadrado de radio `getAccumulatedRadiusOf(s)`
        // tiene que estar en >= s. Se recorre de MAYOR a MENOR status (radios crecientes) y se
        // saltean los radios repetidos: con el mismo cuadrado, el status mas alto ya implica al mas
        // bajo, y al ir de mayor a menor el alto se verifico primero.
        int lastRadius = -1;
        for (int si = nextIdx; si >= 0; si--) {
            ChunkStatus required = statuses.get(si);
            int r;
            try {
                r = step.getAccumulatedRadiusOf(required);
            } catch (RuntimeException e) {
                return; // status fuera de la dependencia del step: no relajar
            }
            if (r == lastRadius) {
                continue;
            }
            lastRadius = r;
            for (int j = this.pos.x - r; j <= this.pos.x + r; j++) {
                for (int k = this.pos.z - r; k <= this.pos.z + r; k++) {
                    GenerationChunkHolder holder = this.cache.get(j, k);
                    if (holder == null || holder.getChunkIfPresentUnchecked(required) == null) {
                        // Falta algo del requisito ACUMULADO: comportamiento vanilla.
                        return;
                    }
                }
            }
        }
        // Todo el cuadrado de la capa siguiente ya tiene el status actual: avanzar SIN esperar
        // el resto del cuadrado grande de la capa previa.
        RELAJADAS.incrementAndGet();
        long tot = RELAJADAS.get();
        if (tot % 2048 == 1) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[BarrierRelax] disparada {} veces (intentos ~{})", tot, tot + INTENTOS.get());
        }
        cir.setReturnValue(null);
    }

    /** [DELTA] 27-10: ⊘ verificar que la relajacion SE DISPARA (el NEUTRAL de `barrier_relax_r16`
     *  podria estar midiendo un mixin aplicado pero inerte - contador de fuego real). */
    private static final java.util.concurrent.atomic.AtomicLong RELAJADAS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong INTENTOS =
            new java.util.concurrent.atomic.AtomicLong();
}
