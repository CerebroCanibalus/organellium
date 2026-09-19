// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.2c
//
// ADR 0006 paso 1.2c — @Overwrite del driving loop de generacion.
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
import team.visceral.organellium.impl.server.EngineConfig;
import team.visceral.organellium.impl.server.scheduler.OrganelliumSchedulingOwner;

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
     * @reason ADR 0006 paso 1.2c: nuestro scheduler es dueno del driving loop.
     */
    @Overwrite
    public void runGenerationTasks() {
        if (!EngineConfig.motorEnabled() || !EngineConfig.ownScheduling()) {
            // Vanilla exacto.
            this.pendingGenerationTasks.forEach(this::runGenerationTask);
            this.pendingGenerationTasks.clear();
            return;
        }
        OrganelliumSchedulingOwner owner = OrganelliumSchedulingOwner.getInstance();
        for (ChunkGenerationTask task : this.pendingGenerationTasks) {
            owner.submit(task);
        }
        this.pendingGenerationTasks.clear();
    }
}
