// [DELTA] (2026-10-27) CARVERS/G1 - PUERTA DE PARIDAD: kernel == oraculo.
//
// Lo que se afirma: para cada chunk del lote, el kernel de GPU devuelve EXACTAMENTE el mismo
// long[] (mismas posiciones, MISMO ORDEN) que la enumeracion CPU (CarveGraph.posiciones). Si
// esto pasa, la geometria que se manda a GPU es la de vanilla y lo unico que queda por validar
// en juego es la aplicacion (mascara + carveBlock).
//
// Sin GPU el test se SALTA (assumeTrue), igual que el resto de puertas GPU de la casa: la
// maquina de desarrollo la tiene y aqui es donde se ejerce.
package team.visceral.organellium.worldgen.carver;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import net.minecraft.core.HolderSet;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.carver.CaveCarverConfiguration;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

class CarveGpuTest {

    private static final int MIN_Y = -64;
    private static final int DEPTH = 384;
    private static final int LADO = 4; // 4x4 chunks por lote

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
    }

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

    private static final CarveGraph.MuestreoY Y_FIJA = rng -> 32;

    @Test
    void elKernelDevuelveLoMismoQueElOraculo() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");
        System.setProperty(CarveGpu.FLAG, "true");
        try {
            CaveCarverConfiguration cfg = config();
            int n = LADO * LADO;
            int[] rango = new int[n * 2];
            int[] coords = new int[n * 2];
            java.util.List<double[]> porChunk = new java.util.ArrayList<>();
            double[] acumulado = new double[4096];
            int dobles = 0;
            int indice = 0;
            int i = 0;

            for (int dx = 0; dx < LADO; dx++) {
                for (int dz = 0; dz < LADO; dz++) {
                    int cx = dx * 7 - 3; // posiciones distintas y con signo
                    int cz = dz * 5 - 3;
                    double[] e = CarveGraph.elipsoides(cfg, 4242L + i, cx, cz, MIN_Y, DEPTH, Y_FIJA);
                    if (dobles + e.length > acumulado.length) {
                        acumulado = java.util.Arrays.copyOf(acumulado, (dobles + e.length) * 2);
                    }
                    System.arraycopy(e, 0, acumulado, dobles, e.length);
                    dobles += e.length;
                    porChunk.add(e);
                    rango[2 * i] = indice;
                    indice += e.length / CarveGraph.CAMPOS;
                    rango[2 * i + 1] = indice;
                    coords[2 * i] = cx;
                    coords[2 * i + 1] = cz;
                    i++;
                }
            }

            double[] elipsoides = java.util.Arrays.copyOf(acumulado, dobles);
            long[][] gpu = CarveGpu.grafos(elipsoides, new double[0], rango, coords, MIN_Y, DEPTH);
            assertNotNull(gpu, "el host GPU devolvio null (build/buffers): " + CarveGpu.resumen());

            for (int c = 0; c < n; c++) {
                int cx = coords[2 * c];
                int cz = coords[2 * c + 1];
                long[] cpu = CarveGraph.posiciones(porChunk.get(c), cx, cz, MIN_Y, DEPTH);
                assertArrayEquals(cpu, gpu[c], "chunk (" + cx + "," + cz + ") difiere del oraculo");
            }
        } finally {
            System.clearProperty(CarveGpu.FLAG);
        }
    }
}