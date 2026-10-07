// [DELTA] Organellium (2026-10-07) - Module: neoforge - L1 (muro de luz)
package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * L1: accessor de diagnostico. Permite leer el estado interno de las tareas
 * varadas (canceladas sin releaseClaim) desde el driver: si su ultimo future
 * pendiente ya esta done, la cadena de re-drive (thenRun -> runGenerationTask)
 * se perdio; si sigue pendiente, el future jamas completa.
 *
 * <p>Interfaz (no clase) a proposit: en ModLauncher solo los interfaces son
 * supertipos reales del target transformado - cast a clase-mixin = invalid.</p>
 */
@Mixin(ChunkGenerationTask.class)
public interface ChunkGenerationTaskAccess {

    @Accessor("scheduledLayer")
    List<CompletableFuture<ChunkResult<ChunkAccess>>> getScheduledLayer();

    @Accessor("markedForCancellation")
    boolean isMarkedForCancellation();
}
