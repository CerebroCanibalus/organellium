// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import team.visceral.organellium.worldgen.Valvula;

/**
 * LA VALVULA (F1 del Corazon, 2026-10-21): <b>el SS en sombra</b>.
 *
 * <p><b>QUE REDIRIGE</b>: la lectura de los vecinos que hace la tarea de STRUCTURE_REFERENCES
 * ({@code ChunkGenerator.createReferences}): {@code region.getChunk(j1, k1)} — que <b>LANZA</b>
 * {@code IllegalStateException("Requested chunk unavailable during world generation")} si el vecino
 * todavia no tiene su SS (o sea: <b>la ola</b>).</p>
 *
 * <p><b>QUE HACE</b>: si el vecino todavia no tiene sus structure starts, los calcula <b>en
 * sombra</b> (en el chunk del vecino, con la MISMA llamada de vanilla) y devuelve ese chunk. El
 * SS es puro => el resultado es identico al de vanilla, y como se escribe en el chunk del vecino,
 * su propia tarea no recalcula => <b>cero trabajo duplicado</b>.</p>
 *
 * <p>Sin la valvula (flag OFF) el metodo es el de vanilla EXACTO.</p>
 *
 * @see docs/plans/valvula-ss.md
 */
@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorValvulaMixin {

    /**
     * Redirige {@code WorldGenLevel.getChunk(int,int)} dentro de {@code createReferences}.
     *
     * <p>El receptor es el {@code WorldGenLevel} (la region). Si no es una {@link WorldGenRegion}
     * (o la valvula esta apagada), se deja el camino de vanilla intacto.</p>
     */
    @Redirect(
            method = "createReferences",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/WorldGenLevel;getChunk(II)Lnet/minecraft/world/level/chunk/ChunkAccess;"))
    private ChunkAccess organellium$valvula$vecinoConStarts(WorldGenLevel level, int x, int z) {
        if (!Valvula.ENABLED || !(level instanceof WorldGenRegion region)) {
            return level.getChunk(x, z);
        }
        WorldGenRegionAccess access = (WorldGenRegionAccess) region;
        GenerationChunkHolder holder;
        try {
            holder = access.getHolderCache().get(x, z);
        } catch (Throwable ignored) {
            return level.getChunk(x, z);
        }
        if (holder == null) {
            // Fuera del cache de la region: que lo decida vanilla.
            return level.getChunk(x, z);
        }
        ChunkAccess chunk = holder.getChunkIfPresentUnchecked(ChunkStatus.EMPTY);
        if (chunk == null) {
            // El chunk del vecino todavia no esta creado: que lo decida vanilla.
            return level.getChunk(x, z);
        }
        if (chunk.getAllStarts().isEmpty()) {
            // EL SS EN SOMBRA: lo calculamos ahora, en su chunk.
            Valvula.asegurarStarts(access.getServerLevel(), chunk);
        }
        return chunk;
    }
}
