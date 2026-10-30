// [DELTA] (2026-10-30) - Module: neoforge
//
// LA PALETA DEL LOD: blockstate -> id de 20 bits y vuelta.
//
// LA DECISION: NO INVENTAMOS PALETA. Usamos el registro de blockstates de vanilla
// (`Block.BLOCK_STATE_REGISTRY`, un `IdMap<BlockState>`) y reservamos el 0 para el aire.
//
// POR QUE NO UNA PALETA PROPIA (como `Mapper.java` de Voxy): Voxy necesita una porque su id tiene
// que sobrevivir a un guardado en disco y a un cambio de version del juego. Nosotros no guardamos
// nada (el mundo es determinista: cualquier seccion se regenera), asi que el id solo tiene que
// vivir lo que vive la sesion. El registro de vanilla ya es exactamente eso, con el indice
// correcto y sin mantenimiento. (o_-)
//
// POR QUE EL +1: el contrato del voxel dice `AIRE == 0` para que una seccion nueva sea un array de
// ceros. Si dependieramos de que `minecraft:air` caiga en el id 0 del registro, cualquier mod que
// registre un bloque antes romperia la igualdad y el aire se volveria un bloque solido. Se reserva
// el 0 y se desplaza: el coste es un `+1` por voxel y la garantia es total. (x_x)
package team.visceral.organellium.worldgen.lod;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Traduccion entre {@link BlockState} y el id de bloque de 20 bits del {@link Voxel}. Ver la
 * cabecera del fichero.
 */
public final class PaletaLod {

    /** El id del aire en el contrato del voxel. (^o^) */
    public static final int AIRE = 0;

    /** Desplazamiento del id del registro: 0 queda reservado para el aire. (o_-) */
    public static final int DESFASE = 1;

    private PaletaLod() {
    }

    /**
     * El id de 20 bits de un estado. El aire es 0 siempre; el resto es el id del registro + 1.
     *
     * <p>No lanza por un estado desconocido del registro (`getId` devuelve -1): eso significaria un
     * blockstate que no esta en el registro, que no deberia existir. Se dice en vez de devolver 0,
     * porque un 0 silencioso convierte ese bloque en aire y el terreno se abre un agujero. (o_O)</p>
     */
    public static int id(BlockState estado) {
        if (estado.isAir()) {
            return AIRE;
        }

        int id = Block.BLOCK_STATE_REGISTRY.getId(estado);

        if (id < 0) {
            throw new IllegalArgumentException("blockstate fuera del registro: " + estado);
        }

        int voxel = id + DESFASE;

        if (voxel > Voxel.MAX_BLOQUE) {
            throw new IllegalStateException("el registro de blockstates pasa de 20 bits: " + voxel);
        }

        return voxel;
    }

    /** Vuelta atras. El 0 es aire. (o_-) */
    public static BlockState estado(int id) {
        if (id == AIRE) {
            return Blocks.AIR.defaultBlockState();
        }

        BlockState estado = Block.BLOCK_STATE_REGISTRY.byId(id - DESFASE);

        if (estado == null) {
            throw new IllegalArgumentException("id de bloque sin estado en el registro: " + id);
        }

        return estado;
    }

    public static boolean esAire(int id) {
        return id == AIRE;
    }
}
