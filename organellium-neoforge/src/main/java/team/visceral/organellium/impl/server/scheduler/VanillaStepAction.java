// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.2
//
// ADR 0006 paso 1.2 — ejecucion REAL de un step delegando a vanilla.
//
// NO reimplementamos la generacion: `ChunkMap.applyStep(holder, step, region)`
// construye el WorldGenContext y llama `ChunkStep.apply(...)` (el pipeline de
// Mojang). Exactamente el patron del `VanillaWorldGenerationDelegate` de C2ME.
//
// La region (`StaticCache2D<GenerationChunkHolder>`) se crea UNA vez por run,
// centrada en el chunk objetivo, con radio = accumulated radius de EMPTY del
// target. Se liberan los holders al terminar (`release()`).

package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.concurrent.CompletableFuture;

/**
 * ADR 0006 paso 1.2 — {@link ChunkStatusDag.StepAction} que delega a vanilla.
 */
public final class VanillaStepAction implements ChunkStatusDag.StepAction {

    private final GeneratingChunkMap chunkMap;
    private final ChunkPyramid pyramid;
    private final StaticCache2D<GenerationChunkHolder> region;

    public VanillaStepAction(GeneratingChunkMap chunkMap, ChunkPyramid pyramid,
                             ChunkPos center, int regionRadius) {
        this.chunkMap = chunkMap;
        this.pyramid = pyramid;
        this.region = StaticCache2D.create(center.x, center.z, regionRadius,
                (x, z) -> chunkMap.acquireGeneration(ChunkPos.asLong(x, z)));
    }

    @Override
    public CompletableFuture<Void> run(ChunkPos pos, ChunkStatus status) {
        GenerationChunkHolder holder = region.get(pos.x, pos.z);
        // holder.applyStep (expuesto via AT): acquireStatusBump + chunkMap.applyStep
        // + completeFuture. Es exactamente lo que hace vanilla; llamar a
        // chunkMap.applyStep directo NO completaria el future que los callers
        // vanilla (getOrCreateFuture) esperan -> cuelgue.
        return holder.applyStep(pyramid.getStepTo(status), chunkMap, region).thenApply(r -> null);
    }

    /** Libera los generation refs de la region (llamar al terminar el run). */
    public void release() {
        region.forEach(chunkMap::releaseGeneration);
    }
}
