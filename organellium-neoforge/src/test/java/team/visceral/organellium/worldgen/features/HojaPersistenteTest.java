// [DELTA] (2026-11-11) - Module: neoforge
//
// LA PUERTA DE LAS HOJAS QUE NO SE PUDEN. El General reporto "las hojas se van muriendo": el
// `foliageProvider` de vanilla entrega el estado con `persistent=false` y `distance=7`, y el random
// tick de `LeavesBlock` pudre cualquier hoja con distance 7 que no vea un tronco cercano. Nosotros
// escribimos los bloques a mano (sin el `updateLeaves` de `TreeFeature`), asi que nadie recalcula esa
// distancia: la copa se deshacia sola.
//
// Y ESTA PUERTA TIENE HISTORIA: la primera version del arreglo ponia `DISTANCE = 0`, y `DISTANCE` es
// un `IntegerProperty` de **1..7** (`BlockStateProperties.DISTANCE`) => `BlockState.setValue` lanza
// `IllegalArgumentException ... not an allowed value` y el arbol se cae al camino de respaldo. Un test
// de ids (como los del oraculo) NO lo ve; hace falta un `BlockState` de verdad. Por eso este test
// arranca vanilla con `TestBootstrap`. (x_x)
package team.visceral.organellium.worldgen.features;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.Test;

class HojaPersistenteTest {

    @Test
    void laHojaDeVanillaQuedaPersistenteYPegada() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        BlockState hoja = Blocks.OAK_LEAVES.defaultBlockState();
        // El punto de partida del bug: el estado por defecto NO es persistente.
        assertEquals(false, hoja.getValue(LeavesBlock.PERSISTENT),
                "el default de vanilla cambio: revisar el supuesto de esta puerta");

        BlockState fija = ArbolesConector.hojaPersistente(hoja);
        assertTrue(fija.getValue(LeavesBlock.PERSISTENT), "la hoja quedo sin PERSISTENT");
        // 1 es el valor valido mas bajo de `DISTANCE` (1..7): con 0, `setValue` lanza.
        assertEquals(7, hoja.getValue(LeavesBlock.DISTANCE), "supuesto del default roto");
        assertEquals(1, fija.getValue(LeavesBlock.DISTANCE), "la distancia no se fijo en 1");
    }

    @Test
    void unBloqueQueNoEsHojaPasaIntacto() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        BlockState tronco = Blocks.OAK_LOG.defaultBlockState();
        assertSame(tronco, ArbolesConector.hojaPersistente(tronco),
                "un tronco no se toca: el helper solo mira las hojas");
    }
}
