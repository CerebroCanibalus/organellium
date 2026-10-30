// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DE LAS CUENTAS DE LA SECCION.
//
// Por que importa: sin estas cuentas el chunk se VE bien y el juego lo trata como vacio (luz,
// entidades, ticking). No da error: da un mundo que no respira. (o_O)
//
// La regla NO es "cuenta los no-aire". Es la de `LevelChunkSection.recalcBlockCounts`:
//   - un bloque suma en noAire si !isEmpty()
//   - y suma OTRA VEZ si su fluido no esta vacio  => EL AGUA CUENTA DOS VECES
//   - ticking      = isRandomlyTicking() del bloque
//   - tickingFluido = isRandomlyTicking() del FLUIDO (el agua NO, la lava SI)
//
// Los numeros van FIJOS (no calculados con las mismas llamadas que usa el codigo) para que el test
// no sea tautologico: si alguien cambia la regla, esto se pone rojo. (x_x)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.PaletaLod;
import team.visceral.organellium.worldgen.lod.Voxel;

class ExtractorContadoresTest {

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static PalettedContainer<BlockState> contenedor() {
        return new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
    }

    private static LodSeccion llena(BlockState estado) {
        LodSeccion s = new LodSeccion(0, 0, 0, 0);
        long v = Voxel.de(PaletaLod.id(estado), 0, 0);
        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    s.poner(x, y, z, v);
                }
            }
        }
        return s;
    }

    private static Extractor.Contadores cuentas(BlockState estado) {
        return Extractor.extraer(llena(estado), 0, 0, 0, contenedor());
    }

    /** Piedra: 4096 no-vacios, nada aleatorio, ningun fluido. (o_-) */
    @Test
    void piedra() {
        Extractor.Contadores c = cuentas(Blocks.STONE.defaultBlockState());

        assertEquals(4096, c.noAire(), "noAire");
        assertEquals(0, c.ticking(), "ticking");
        assertEquals(0, c.tickingFluido(), "tickingFluido");
    }

    /**
     * Agua: 4096 bloques + 4096 FLUIDOS = 8192. Si alguien implementa "cuenta los no-aire" a secas,
     * saca 4096 y este test lo caza. (o_O)
     */
    @Test
    void elAguaCuentaDosVeces() {
        Extractor.Contadores c = cuentas(Blocks.WATER.defaultBlockState());

        assertEquals(8192, c.noAire(), "el agua suma bloque Y fluido");
        assertEquals(0, c.ticking(), "el agua no tickea como bloque");
        assertEquals(0, c.tickingFluido(), "el agua NO tickea como fluido (la lava si)");
    }

    /**
     * Lava: 8192, y tickea DOS VECES — como bloque (LiquidBlock programa su propio tick) y como
     * fluido. Es el caso que separa "contar bloques" de "contar como vanilla". (o_O)
     */
    @Test
    void laLavaTickeaComoBloqueYComoFluido() {
        Extractor.Contadores c = cuentas(Blocks.LAVA.defaultBlockState());

        assertEquals(8192, c.noAire(), "la lava suma bloque Y fluido");
        assertEquals(4096, c.ticking(), "el bloque de lava SI tickea (LiquidBlock)");
        assertEquals(4096, c.tickingFluido(), "el fluido de la lava tambien tickea");
    }

    /** Hierba: tickea como bloque. (o_-) */
    @Test
    void laHierbaTickeaComoBloque() {
        Extractor.Contadores c = cuentas(Blocks.GRASS_BLOCK.defaultBlockState());

        assertEquals(4096, c.noAire(), "noAire");
        assertEquals(4096, c.ticking(), "la hierba tickea");
        assertEquals(0, c.tickingFluido(), "tickingFluido");
    }

    /** Media seccion de piedra, media de aire: las cuentas son de LO QUE HAY. (o_-) */
    @Test
    void mediaSeccionDeAire() {
        LodSeccion llena = new LodSeccion(0, 0, 0, 0);
        long piedra = Voxel.de(PaletaLod.id(Blocks.STONE.defaultBlockState()), 0, 0);
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    llena.poner(x, y, z, piedra);
                }
            }
        }

        Extractor.Contadores c = Extractor.extraer(llena, 0, 0, 0, contenedor());

        // La subseccion (0,0,0) son los bloques y=0..15: la mitad de abajo (y=0..7) tiene piedra.
        assertEquals(8 * 16 * 16, c.noAire(), "noAire de la mitad de abajo");
        assertEquals(0, c.ticking(), "ticking");
        assertEquals(0, c.tickingFluido(), "tickingFluido");
    }
}
