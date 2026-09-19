// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.2b
//
// ADR 0006 paso 1.2b — ejecucion REAL de un step delegando a vanilla + LOCKS
// por area de escritura (mecanismo de C2ME: runTaskWithLockRadius).
//
// NO reimplementamos la generacion: `holder.applyStep(step, chunkMap, region)`
// -> `chunkMap.applyStep` -> `ChunkStep.apply` (pipeline de Mojang) y completa
// el future del holder. Exactamente lo que hace vanilla.
//
// SEGURIDAD: antes de ejecutar, se adquieren locks de los chunks que el step
// puede TOCAR: area (2*blockStateWriteRadius+1)^2. SURFACE/CARVERS/NOISE tienen
// radius 0 -> lock de 1 chunk -> paralelismo total. FEATURES radius 1 -> 3x3 ->
// vecinos solapados se serializan, lejanos paralelizan. Adquisicion atomica.

package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import team.visceral.cytoplasm.scheduler.lock.ChunkAreaLock;

import java.util.concurrent.CompletableFuture;

/**
 * ADR 0006 paso 1.2b — {@link ChunkStatusDag.StepAction} que delega a vanilla,
 * con locks por area de escritura.
 */
public final class VanillaStepAction implements ChunkStatusDag.StepAction {

    private final GeneratingChunkMap chunkMap;
    private final ChunkPyramid pyramid;
    private final StaticCache2D<GenerationChunkHolder> region;
    private final ChunkAreaLock areaLock;

    public VanillaStepAction(GeneratingChunkMap chunkMap, ChunkPyramid pyramid,
                             ChunkPos center, int regionRadius, ChunkAreaLock areaLock) {
        this.chunkMap = chunkMap;
        this.pyramid = pyramid;
        this.region = StaticCache2D.create(center.x, center.z, regionRadius,
                (x, z) -> chunkMap.acquireGeneration(ChunkPos.asLong(x, z)));
        this.areaLock = areaLock;
    }

    @Override
    public CompletableFuture<Void> run(ChunkPos pos, ChunkStatus status) {
        GenerationChunkHolder holder = region.get(pos.x, pos.z);
        ChunkStep step = pyramid.getStepTo(status);
        int radius = Math.max(0, step.blockStateWriteRadius());
        long[] area = area(pos, radius);
        // Lock del area -> corre cuando ningun otro step que toque esos chunks
        // este en vuelo. Release automatico al completar.
        return areaLock.submit(area, () ->
                holder.applyStep(step, chunkMap, region).thenApply(r -> null));
    }

    /** Claves de chunk del area (2*radius+1)^2 centrada en {@code pos}. */
    public static long[] area(ChunkPos pos, int radius) {
        long[] keys = new long[(radius * 2 + 1) * (radius * 2 + 1)];
        int i = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                keys[i++] = ChunkPos.asLong(pos.x + dx, pos.z + dz);
            }
        }
        return keys;
    }

    /** Libera los generation refs de la region (llamar al terminar el run). */
    public void release() {
        region.forEach(chunkMap::releaseGeneration);
    }
}
