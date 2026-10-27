// [DELTA] Organellium (2026-10-06) - Module: neoforge - E2 (mecanismo B)
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.ChunkDispatchStats;

import java.util.concurrent.CompletableFuture;

/**
 * E2: estampa [A] en el enqueue de la tarea de generacion.
 *
 * <p>Via real (extract ChunkMap:655): {@code runGenerationTask} hace
 * {@code worldgenMailbox.tell(message(pos, ...))} — el ENTRY de este metodo es
 * el momento "tarea lista, a punto de entrar a la cola del sorter". Se registra
 * tanto el dispatch inicial ({@code runGenerationTasks}) como cada resume
 * ({@code future.thenRun(() -> runGenerationTask(task))}).</p>
 *
 * <p><b>L1 (muro de luz, 2026-10-07): liberacion sincrona de canceladas.</b>
 * Vanilla despacha TODO por el sorter con {@code holder::getQueueLevel} como
 * prioridad. Las tareas viejas reemplazadas (rescheduleChunkTask) se cancelan
 * con {@code markForCancellation} y su re-drive entra al bucket de queueLevel
 * 42+ (chunk completado, nivel subido) — el sorter drena ASCENDENTE, asi que
 * ese bucket se starvea mientras exista trabajo de nivel 33 = TODO el pregen.
 * Resultado medido: ~97% de canceladas sin releaseClaim -> generationRefCount
 * varado -> processUnloads salta todo (pUnl=0) -> chunks/luz O(area) -> heap
 * al techo -> OOM en radio 64. Fix: las canceladas corren runUntilWait()
 * SINCOLA en el calling thread (cancelado = solo drena futures y libera;
 * nunca agenda capas nuevas) y no entran al sorter. Kill-switch:
 * {@code organellium.pregen.syncRelease}.</p>
 */
@Mixin(ChunkMap.class)
public abstract class ChunkMapDispatchMixin {

    /**
     * L1: kill-switch de la liberacion sincrona.
     *
     * <p><b>[DELTA] 2026-10-20 - EL DEFAULT DEL CODIGO TIENE QUE SER EL DEL GRADLE.</b>
     * Este flag declaraba {@code Boolean.getBoolean(...)} (ausente = FALSE) mientras el
     * {@code build.gradle.kts} lo reenviaba con {@code getOrElse("true")}. Consecuencia:
     * <ul>
     *   <li>en DEV ({@code gradlew runClient}) el Gradle inyecta la property => L1 ON;</li>
     *   <li>en el <b>JAR INSTALADO</b> (el juego de verdad) NO hay Gradle => la property no
     *       existe => L1 <b>OFF</b> => las tareas canceladas NO sueltan sus claims =>
     *       {@code generationRefCount} huerfano => los chunks viejos no se descargan => tras
     *       un teletransporte lejos el area nueva no llega (y el heap se llena).</li>
     * </ul>
     * O sea: <b>el juego que se juega NO es el que se midio en dev</b>. Por eso el default
     * vive en el CODIGO (patron canonico del proyecto: {@code parseBoolean(getProperty(f,"true"))})
     * y el Gradle solo lo REENVIA con {@code orNull} (para no pisar el default del codigo).
     * Auditoria: {@code scripts/audit_flag_defaults.py} (gate, exit 1 si diverge).</p>
     */
    @Unique
    private static final boolean SYNC_RELEASE =
            Boolean.parseBoolean(System.getProperty("organellium.pregen.syncRelease", "true"));

    @Shadow
    private void runGenerationTask(ChunkGenerationTask task) {
        throw new AssertionError();
    }

    @Inject(method = "runGenerationTask", at = @At("HEAD"), cancellable = true)
    private void organellium$onTaskEnqueued(ChunkGenerationTask task, CallbackInfo ci) {
        if (SYNC_RELEASE
                && ((team.visceral.organellium.worldgen.mixin.server.ChunkGenerationTaskAccess) task)
                        .isMarkedForCancellation()) {
            // Fuera del sorter: la cancelada solo drena/libera, jamas hace trabajo.
            ci.cancel();
            CompletableFuture<?> f = task.runUntilWait();
            if (f != null) {
                f.thenRun(() -> this.runGenerationTask(task));
            }
            return;
        }
        ChunkDispatchStats.getInstance().onTaskEnqueued(task);
    }
}
