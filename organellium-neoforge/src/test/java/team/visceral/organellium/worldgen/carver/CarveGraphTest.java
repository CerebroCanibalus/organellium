// [DELTA] (2026-10-27) ORACULO DE CARVERS (G1): puerta del oraculo.
// Lo que se afirma aqui: (a) la geometria es DETERMINISTA con la misma semilla, (b) todas las
// posiciones caen dentro del chunk centro y del rango vertical de generacion, (c) produce
// geometria de verdad (no un array vacio por un bug de signo). La paridad contra vanilla NO se
// puede probar en JUnit (necesita CarvingContext/Aquifer): su puerta es la corrida en juego.
// La paridad del KERNEL contra este oraculo si es JUnit, y va en la fase siguiente. (o_O)
package team.visceral.organellium.worldgen.carver;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

class CarveGraphTest {

    private static final int MIN_Y = -64;
    private static final int DEPTH = 384;

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

    /** Config de cuevas con proveedores CONSTANTES: la geometria se ejercita sin ChunkGenerator. */
    private static CaveCarverConfiguration config() {
        return new CaveCarverConfiguration(
                1.0F,
                ConstantHeight.of(VerticalAnchor.absolute(32)),
                ConstantFloat.of(0.1F),
                VerticalAnchor.aboveBottom(8),
                HolderSet.direct(Blocks.STONE.builtInRegistryHolder()),
                ConstantFloat.of(1.0F),
                ConstantFloat.of(1.0F),
                ConstantFloat.of(0.0F));
    }

    /** Muestreo de Y constante: no consume RNG (en produccion lo hace el HeightProvider real). (o_-) */
    private static final CarveGraph.MuestreoY Y_FIJA = rng -> 32;

    @Test
    void esDeterministaConLaMismaSemilla() {
        CaveCarverConfiguration cfg = config();
        long[] a = CarveGraph.cuevasEnOrden(cfg, 1234L, 0, 0, MIN_Y, DEPTH, Y_FIJA);
        long[] b = CarveGraph.cuevasEnOrden(cfg, 1234L, 0, 0, MIN_Y, DEPTH, Y_FIJA);
        assertArrayEquals(a, b, "misma semilla = mismo grafo");
    }

    @Test
    void semillasDistintasDanGrafosDistintos() {
        CaveCarverConfiguration cfg = config();
        long[] a = CarveGraph.cuevasEnOrden(cfg, 1L, 0, 0, MIN_Y, DEPTH, Y_FIJA);
        long[] b = CarveGraph.cuevasEnOrden(cfg, 999L, 0, 0, MIN_Y, DEPTH, Y_FIJA);
        assertNotEquals(a.length + ":" + java.util.Arrays.hashCode(a),
                b.length + ":" + java.util.Arrays.hashCode(b), "semillas distintas, grafos distintos");
    }

    @Test
    void todasLasPosicionesCaenEnElChunkYEnElRango() {
        CaveCarverConfiguration cfg = config();
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                for (long semilla = 0; semilla < 4; semilla++) {
                    long[] grafo = CarveGraph.cuevasEnOrden(cfg, semilla, cx, cz, MIN_Y, DEPTH, Y_FIJA);
                    for (long p : grafo) {
                        int x = BlockPos.getX(p);
                        int y = BlockPos.getY(p);
                        int z = BlockPos.getZ(p);
                        int lx = x - (cx << 4);
                        int lz = z - (cz << 4);
                        assertTrue(lx >= 0 && lx <= 15, "x fuera del chunk centro: " + lx);
                        assertTrue(lz >= 0 && lz <= 15, "z fuera del chunk centro: " + lz);
                        assertTrue(y > MIN_Y && y < MIN_Y + DEPTH, "y fuera de generacion: " + y);
                    }
                }
            }
        }
    }

    @Test
    void produceGeometriaDeVerdad() {
        CaveCarverConfiguration cfg = config();
        int total = 0;
        for (long semilla = 0; semilla < 8; semilla++) {
            total += CarveGraph.cuevasEnOrden(cfg, semilla, 0, 0, MIN_Y, DEPTH, Y_FIJA).length;
        }
        assertTrue(total > 0, "el oraculo no emitio ni una posicion: hay un bug de signo o de orden");
    }
}