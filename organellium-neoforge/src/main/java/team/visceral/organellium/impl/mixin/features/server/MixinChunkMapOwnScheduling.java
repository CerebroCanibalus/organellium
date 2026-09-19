// [DELTA] Organellium (2026-09-18/19) - Module: neoforge - ADR 0006 paso 1.2c + SAFE_PHASES
//
// ADR 0006 paso 1.2c — @Overwrite del driving loop de generacion.
//
// Vanilla manda los `ChunkGenerationTask` a UN hilo (`worldgenMailbox`). Con
// `ownScheduling` ON, los manda a NUESTRO pool (OrganelliumSchedulingOwner).
// La seguridad de paralelizar la da `MixinGenerationChunkHolderAreaLock`
// (locks por blockStateWriteRadius en cada holder.applyStep).
//
// SAFE_PHASES (2026-09-19): el pool corre SOLO tareas con targetStatus anterior
// a FEATURES (EMPTY, STRUCTURE_STARTS, STRUCTURE_REFERENCES, BIOMES, NOISE,
// SURFACE, CARVERS). Las tareas con target >= FEATURES (FEATURES, INITIALIZE_LIGHT,
// LIGHT, SPAWN, FULL) van al vanilla `runGenerationTask` que las procesa via el
// `worldgenMailbox` single-thread. Esto evita deadlock: las fases UNSAFE pueden
// retornar futures que dependen del server thread; si las corre un worker del
// pool, el worker espera al server thread que esta bloqueado en `managedBlock`.
//
// Gated: motor.enabled AND cyt.ownScheduling. OFF -> vanilla EXACTO.

package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.chunk.status.ChunkStatus;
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
     * @reason ADR 0006 paso 1.2c + SAFE_PHASES (2026-09-19).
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
            // SAFE_PHASES routing: BIOMES/NOISE/SURFACE/CARVERS al pool;
            // FEATURES/LIGHT/SPAWN/FULL al vanilla mailbox (single-thread).
            if (isSafeTarget(task.targetStatus)) {
                owner.submit(task);
            } else {
                this.runGenerationTask(task);
            }
        }
        this.pendingGenerationTasks.clear();
    }

    /**
     * Una tarea es SAFE si su targetStatus es anterior a FEATURES. Esto
     * garantiza que `runUntilWait()` no encontrara un future pendiente que
     * requiera el server thread para completarse. Patron de C2ME
     * (`SchedulingManager.SAFE_PHASES`).
     */
    private static boolean isSafeTarget(ChunkStatus target) {
        return target.isBefore(ChunkStatus.FEATURES);
    }
}
