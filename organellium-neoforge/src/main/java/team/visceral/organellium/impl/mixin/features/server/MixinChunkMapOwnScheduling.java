// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.2c
//
// ADR 0006 paso 1.2c - @Overwrite del driving loop de generacion.
//
// Vanilla manda los `ChunkGenerationTask` a UN hilo (`worldgenMailbox`). Con
// `ownScheduling` ON, los manda a NUESTRO pool (OrganelliumSchedulingOwner).
// La seguridad de paralelizar la da `MixinGenerationChunkHolderAreaLock`
// (locks por blockStateWriteRadius en cada holder.applyStep).
//
// Gated: motor.enabled AND cyt.ownScheduling. OFF -> vanilla EXACTO.

package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import team.visceral.organellium.impl.server.OrganelliumGenerationDriver;
import team.visceral.organellium.impl.server.scheduler.OrganelliumChunkScheduler;

import java.util.ArrayList;
import java.util.List;

@Mixin(ChunkMap.class)
public abstract class MixinChunkMapOwnScheduling {

    @Shadow
    @Final
    private List<ChunkGenerationTask> pendingGenerationTasks;

    /** Dimension de ESTE ChunkMap: el scheduler es overworld-only (ver accept() abajo). */
    @Shadow
    @Final
    ServerLevel level;

    @Shadow
    private void runGenerationTask(ChunkGenerationTask task) {
        throw new AssertionError();
    }

    /**
     * @author Organellium
     * @reason ADR 0006 paso 1.2c + M1 de docs/perf/plan-own-flow.md, y desde 2026-09-21 el
     * scheduler completo (docs/perf/scheduler-design.md).
     *
     * <p><b>OFF (default) = vanilla exacto</b>: cada task va al `worldgenMailbox` single-thread.</p>
     *
     * <p><b>organellium.scheduler ON</b>: se dirige a nivel de STEP con el
     * {@link OrganelliumChunkScheduler} (DAG + orden de color). Es el camino nuevo: la unidad
     * pasa a ser el step de un chunk, no la task con su huella de 12.</p>
     *
     * <p><b>organellium.driver.parallel ON</b>: el camino viejo por task, que se conserva para
     * los A/B y deshabilitado por default (medido: -26% por robarle hilos al offload).</p>
     */
    @Overwrite
    public void runGenerationTasks() {
        // Copiar-y-limpiar ANTES de despachar: ningun otro hilo debe observar ni mutar esta lista
        // (vanilla asume un solo hilo, y lo es: scheduleGenerationTask solo se alcanza desde el
        // camino de cambio de ticket, en el server thread).
        List<ChunkGenerationTask> batch = this.pendingGenerationTasks.isEmpty()
                ? List.of()
                : new ArrayList<>(this.pendingGenerationTasks);
        this.pendingGenerationTasks.clear();

        if (OrganelliumChunkScheduler.ENABLED && this.level.dimension() == Level.OVERWORLD) {
            // SOLO overworld (fix P6 2026-10-05): el scheduler es single-instance con claves
            // solo-por-posicion; con dos dimensiones activas (los gametests corren en una
            // dimension de 16 secciones y el overworld tiene 24) los chunks se cruzaban y un
            // ProtoChunk del overworld se promovio a LevelChunk de la otra dimension ->
            // ArrayIndexOutOfBoundsException en LevelChunk.<init> (postProcessing 16 vs 24).
            // Las demas dimensiones siguen el camino vanilla de abajo.
            // El scheduler se llama SIEMPRE, incluso con la lista vacia: es su pulso por tick
            // (barrido de demanda). Con `return` temprano se quedaba sin latido y se clava.
            OrganelliumChunkScheduler.getInstance()
                    .accept((ChunkMap) (Object) this, batch);
            return;
        }

        if (batch.isEmpty()) {
            return;
        }

        if (!OrganelliumGenerationDriver.ENABLED) {
            // Vanilla exacto, pero con el batch que ya copiamos.
            for (ChunkGenerationTask task : batch) {
                this.runGenerationTask(task);
            }
            return;
        }

        OrganelliumGenerationDriver driver = OrganelliumGenerationDriver.getInstance();
        for (ChunkGenerationTask task : batch) {
            driver.dispatch(task);
        }
    }
}
