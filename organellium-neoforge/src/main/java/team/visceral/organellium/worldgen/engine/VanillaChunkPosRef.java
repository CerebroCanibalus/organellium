// [DELTA]
// [PENDIENTE] ADR 0008: adaptador MC<->engine SIN INSTANCIAR - ver AGENTS.md > COMPONENTES SIN CABLEAR
package team.visceral.organellium.worldgen.engine;

import net.minecraft.world.level.ChunkPos;
import team.visceral.organellium.worldgen.api.ChunkPosRef;

/**
 * Implementacion de ChunkPosRef que delega a vanilla.
 *
 * <p>Ver ADR 0008 para el diseno completo.
 */
public class VanillaChunkPosRef implements ChunkPosRef {

    private final ChunkPos pos;

    public VanillaChunkPosRef(ChunkPos pos) {
        this.pos = pos;
    }

    @Override
    public int getX() {
        return pos.x;
    }

    @Override
    public int getZ() {
        return pos.z;
    }

    @Override
    public long asLong() {
        return pos.toLong();
    }

    @Override
    public int chebyshevDistanceTo(ChunkPosRef other) {
        return Math.max(Math.abs(getX() - other.getX()), Math.abs(getZ() - other.getZ()));
    }
}
