// [DELTA] (2026-10-30) - Module: neoforge
//
// EL GATE DE LA PALETA: que el aire sea 0 SIEMPRE y que la ida y vuelta devuelva el mismo estado.
//
// El fallo que evita es silencioso y feo: si el aire no cae en el 0, una seccion recien creada
// (todo ceros) deja de estar vacia y aparece un cubo de "bloque 0" donde no hay nada; y si dos
// estados comparten id, el terreno pierde bloques sin un solo error. (o_O)
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PaletaLodTest {

    @BeforeAll
    static void arrancarVanilla() {
        // El registro de blockstates lo llena TestBootstrap (sin FML queda vacio y getId da -1).
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** Las tres aires son el 0: si alguna se colase, el 0 dejaria de significar "nada". (^o^) */
    @Test
    void lasTresAiresSonCero() {
        assertEquals(PaletaLod.AIRE, PaletaLod.id(Blocks.AIR.defaultBlockState()));
        assertEquals(PaletaLod.AIRE, PaletaLod.id(Blocks.CAVE_AIR.defaultBlockState()));
        assertEquals(PaletaLod.AIRE, PaletaLod.id(Blocks.VOID_AIR.defaultBlockState()));
        assertTrue(PaletaLod.esAire(PaletaLod.AIRE));
        assertEquals(Blocks.AIR.defaultBlockState(), PaletaLod.estado(PaletaLod.AIRE));
    }

    /** Ida y vuelta con bloques reales, incluidos los que no son cubo (agua, hojas). (o_-) */
    @Test
    void idaYVueltaConBloquesReales() {
        BlockState[] estados = {
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.OAK_LEAVES.defaultBlockState(),
            Blocks.OAK_LOG.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.SNOW_BLOCK.defaultBlockState(),
        };

        for (BlockState e : estados) {
            int id = PaletaLod.id(e);
            assertNotEquals(PaletaLod.AIRE, id, "un bloque no puede caer en el 0: " + e);
            assertTrue(id <= Voxel.MAX_BLOQUE, "el id no cabe en 20 bits: " + id);
            assertSame(e, PaletaLod.estado(id), "ida y vuelta: " + e);
        }
    }

    /** Dos estados distintos, dos ids distintos (el registro garantiza el inverso; se comprueba). (x_x) */
    @Test
    void losIdsNoSeRepiten() {
        BlockState[] estados = {
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.GRASS_BLOCK.defaultBlockState(),
            Blocks.WATER.defaultBlockState(),
            Blocks.LAVA.defaultBlockState(),
        };
        Set<Integer> ids = new HashSet<>();

        for (BlockState e : estados) {
            assertTrue(ids.add(PaletaLod.id(e)), "id repetido para " + e);
        }
    }
}
