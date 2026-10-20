// [DELTA] Organellium (2026-10-06) - Module: neoforge - E2 (mecanismo B)
// [DELTA] Organellium (2026-10-07) - L1: guards de liberacion sincrona (syncRelease).
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ChunkGenerationTask;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.ChunkDispatchStats;
import team.visceral.organellium.worldgen.ChunkOracle;
import team.visceral.organellium.worldgen.GenerationTaskGuard;

import java.util.concurrent.CompletableFuture;

/**
 * E2: estampa [B] (mensaje servido) y delimita la atribucion.
 *
 * <p>La cadena real (extract): el lambda dentro de
 * {@code worldgenMailbox.tell(message(...))} invoca
 * {@code task.runUntilWait()} en el hilo worldgen; ahi DENTRO corren
 * {@code scheduleLayer -> applyStep -> step.apply} INLINE. Por eso:</p>
 * <ul>
 *   <li>HEAD  = [B] "servido" (fin de la cola del sorter/mailbox).</li>
 *   <li>RETURN = fin de la atribucion (el paso inline ya ocurrio dentro).</li>
 * </ul>
 *
 * <p><b>L1 syncRelease</b>: al cancelar, la tarea se libera SINCRONAMENTE
 * (cadena propia, fuera del sorter que la starvea). Los guards de
 * {@link GenerationTaskGuard} hacen inocuas las carreras con el mensaje stale
 * del sorter y con la cadena future-&gt;thenRun: single-flight por tarea en
 * {@code runUntilWait} y {@code releaseClaim} idempotente.</p>
 */
@Mixin(ChunkGenerationTask.class)
public abstract class ChunkGenerationTaskMixin {

    /**
     * L1: kill-switch de la liberacion sincrona (mismo flag que el funnel).
     *
     * <p><b>[DELTA] 2026-10-20 - default = TRUE (y tiene que COINCIDIR con el del funnel,
     * {@code ChunkMapDispatchMixin})</b>: el flag declaraba {@code Boolean.getBoolean(...)}
     * (ausente = FALSE) mientras el Gradle lo reenviaba con {@code getOrElse("true")} ⇒ en el
     * JAR INSTALADO (sin Gradle) el muro anti-claims-huerfanos quedaba OFF ⇒ los chunks viejos
     * no se descargaban nunca (y tras un teletransporte lejos el area nueva no llegaba).
     * El default vive en el CODIGO; el Gradle solo reenvia con {@code orNull}.
     * Auditoria: {@code scripts/audit_flag_defaults.py}.</p>
     */
    @Unique
    private static final boolean SYNC_RELEASE =
            Boolean.parseBoolean(System.getProperty("organellium.pregen.syncRelease", "true"));

    @Inject(method = "runUntilWait", at = @At("HEAD"), cancellable = true)
    private void organellium$onServed(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        // L1: single-flight. Otra invocacion de la MISMA tarea en curso -> abortar
        // sin tocar estado (null = "nada mas" para todos los callers vanilla).
        if (SYNC_RELEASE && !GenerationTaskGuard.beginRun((Object) this)) {
            cir.setReturnValue(null);
            return;
        }
        ChunkDispatchStats.getInstance().onTaskServed((Object) this);
        // ORACULO (paso 2): la tarea volvio a ejecutar -> deja de estar PARKADA.
        ChunkOracle.resumed((ChunkGenerationTask) (Object) this);
    }

    @Inject(method = "runUntilWait", at = @At("RETURN"))
    private void organellium$onExit(CallbackInfoReturnable<CompletableFuture<?>> cir) {
        // L1: solo el dueño del run libera el lock (el skipeado hace remove de un
        // hilo ajeno = no-op). Con syncRelease OFF nunca hubo lock: no-op igual.
        GenerationTaskGuard.endRun((Object) this);
        ChunkDispatchStats.getInstance().onTaskExit();
        // ORACULO (paso 2): el future devuelto dice si quedo PARKADA (pendiente) o no.
        ChunkOracle.parked((ChunkGenerationTask) (Object) this, cir.getReturnValue(),
                ((ChunkGenerationTaskAccess) (Object) this).getScheduledLayer());
    }

    // L1: ciclo de vida create/releaseClaim (contadores de tareas vivas).
    @Inject(method = "create", at = @At("RETURN"))
    private static void organellium$onCreate(CallbackInfoReturnable<ChunkGenerationTask> cir) {
        ChunkDispatchStats.getInstance().onTaskCreated(cir.getReturnValue());
    }

    @Inject(method = "releaseClaim", at = @At("HEAD"), cancellable = true)
    private void organellium$onReleaseHead(CallbackInfo ci) {
        // [DELTA] 2026-10-20: EL GUARD DE RELEASE ES **SIEMPRE** ACTIVO (antes solo con
        // SYNC_RELEASE). Motivo: `releaseClaim` NO es idempotente (decrementa el
        // `generationRefCount` de los 289 holders de la tarea) y llamarlo dos veces tira
        // "More releases than claims". Con el scheduler propio hay DOS llamadores posibles (el
        // de vanilla dentro de `runUntilWait` y el nuestro al descartar una tarea de una epoca
        // vieja) => el release tiene que ser single-flight SIEMPRE. Con este guard: el primero
        // que llega libera, el segundo es no-op.
        if (!GenerationTaskGuard.claimRelease((Object) this)) {
            // Ya libero (stale del sorter, cadena doble o descarte nuestro) -> no-op sin crash
            // ("More releases than claims") ni doble conteo.
            ci.cancel();
            return;
        }
        ChunkDispatchStats.getInstance().onTaskReleased((Object) this);
    }

    @Inject(method = "releaseClaim", at = @At("RETURN"))
    private void organellium$onRelease(CallbackInfo ci) {
        // [DELTA] 2026-10-20: el conteo de release pasa a HEAD (guard single-flight siempre
        // activo) => el RETURN ya no cuenta (contaria dos veces la misma liberacion).
        // El caso del release CANCELADO por el guard (HEAD cancela) tampoco cuenta: la tarea
        // NO se libero de verdad => no es una liberacion.
    }

    @Inject(method = "markForCancellation", at = @At("RETURN"))
    private void organellium$onCancel(CallbackInfo ci) {
        ChunkDispatchStats.getInstance().onTaskCancelled((Object) this);
        // L1: liberar en el MOMENTO del cancelamiento, fuera del sorter. Si la
        // tarea esta corriendo ahora (dueño activo), el guard aborta esta cadena
        // y la cadena propia de la tarea libera en su siguiente hop.
        if (SYNC_RELEASE) {
            organellium$syncChain((ChunkGenerationTask) (Object) this);
        }
    }

    /**
     * Cadena de liberacion sincrona: runUntilWait (guardado) y, si devuelve un
     * future pendiente, re-encadena async hasta que drene y libere.
     */
    @Unique
    private void organellium$syncChain(ChunkGenerationTask task) {
        CompletableFuture<?> f = task.runUntilWait();
        if (f != null) {
            f.thenRun(() -> organellium$syncChain(task));
        }
    }
}
