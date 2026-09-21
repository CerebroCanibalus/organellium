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
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import team.visceral.organellium.impl.server.OrganelliumGenerationDriver;

import java.util.ArrayList;
import java.util.List;

@Mixin(ChunkMap.class)
public abstract class MixinChunkMapOwnScheduling {

    @Shadow
    @Final
    private List<ChunkGenerationTask> pendingGenerationTasks;

    @Shadow
    private void runGenerationTask(ChunkGenerationTask task) {
        throw new AssertionError();
    }

    /**
     * @author Organellium
     * @reason ADR 0006 paso 1.2c + M1 de docs/perf/plan-own-flow.md.
     *
     * <p><b>OFF (default) = vanilla exacto</b>: cada task va al `worldgenMailbox` single-thread.</p>
     *
     * <p><b>ON</b>: las tasks se despachan a NUESTRO pool. Ese hilo unico es el punto de
     * serializacion que nos deja en parallelism 2.11 contra el techo de Amdahl 2.84.</p>
     */
    @Overwrite
    public void runGenerationTasks() {
        if (!OrganelliumGenerationDriver.ENABLED) {
            this.pendingGenerationTasks.forEach(this::runGenerationTask);
            this.pendingGenerationTasks.clear();
            return;
        }

        // Copiar-y-limpiar ANTES de despachar: asi ningun hilo del pool puede observar ni
        // mutar la lista mientras la recorremos (vanilla asume que esta lista es de un solo
        // hilo, y lo es: `scheduleGenerationTask` solo se alcanza desde el camino de cambio
        // de ticket, en el server thread).
        if (this.pendingGenerationTasks.isEmpty()) {
            return;
        }
        List<ChunkGenerationTask> batch = new ArrayList<>(this.pendingGenerationTasks);
        this.pendingGenerationTasks.clear();

        OrganelliumGenerationDriver driver = OrganelliumGenerationDriver.getInstance();
        for (ChunkGenerationTask task : batch) {
            driver.dispatch(task);
        }
    }
}
