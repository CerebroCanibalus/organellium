// [DELTA] (2026-10-27) CARVERS/G1 - PUERTA DE PARIDAD: kernel == oraculo.
// [DELTA] (2026-10-28) fp32 por defecto: la paridad EXACTA se prueba en fp64 (marcha atras viva) y
// en fp32 se prueba DETERMINISMO + cota de divergencia. Motivo: en Pascal fp64 es 1/32 de fp32 y
// el kernel era el cuello; el criterio del proyecto es determinismo y compatibilidad, no
// bit-exactitud (L11-12), pero eso hay que MEDIRLO, no suponerlo. (o_o)
//
// Lo que se afirma:
//  - fp64: para cada chunk, el kernel devuelve EXACTAMENTE el mismo long[] (mismas posiciones,
//    MISMO ORDEN) que la enumeracion CPU (CarveGraph.posiciones).
//  - fp32: dos ejecuciones dan el MISMO resultado (determinismo) y el conjunto de posiciones
//    difiere del oraculo en menos de una cota medida (bordes de elipsoide).
//
// Sin GPU el test se SALTA (assumeTrue), igual que el resto de puertas GPU de la casa.
package team.visceral.organellium.worldgen.carver;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.HolderSet;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.util.valueproviders.UniformFloat;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.carver.CanyonCarverConfiguration;
import net.minecraft.world.level.levelgen.carver.CarverDebugSettings;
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

    /** Cota de divergencia admitida en fp32 (fraccion de posiciones del oraculo). (mu_mu) */
    private static final double COTA_FP32 = 0.02;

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

    /** Canones: `distanceFactor` corto para que la caminata no se eternice. (mu_mu) */
    private static CanyonCarverConfiguration canones() {
        CanyonCarverConfiguration.CanyonShapeConfiguration forma =
                new CanyonCarverConfiguration.CanyonShapeConfiguration(
                        ConstantFloat.of(0.5F), UniformFloat.of(0.5F, 1.5F), 1,
                        ConstantFloat.of(1.0F), 0.5F, 1.0F);
        return new CanyonCarverConfiguration(1.0F,
                ConstantHeight.of(VerticalAnchor.absolute(32)), ConstantFloat.of(0.1F),
                VerticalAnchor.aboveBottom(8), CarverDebugSettings.DEFAULT,
                HolderSet.direct(Blocks.STONE.builtInRegistryHolder()), ConstantFloat.of(0.0F),
                forma);
    }

    /**
     * [DELTA] (2026-10-28) PUERTA DE `grafoDeLote`: la celda concatena los grafos de N chunks y
     * desplaza los indices de tunel de canon. Ese remapeo es HOST y no lo toca ningun otro test
     * (el camino CPU de `CarveCelda` va por `CarveGraph.posiciones`, no por aqui). Si falta, el
     * segundo chunk en adelante indexa la tabla de anchuras equivocada y la mascara cambia sin
     * ningun error visible. (x_x)
     */
    @Test
    void elLoteDeCeldaRemapeaBienLosTunelesDeCanonEnFp64() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");
        System.setProperty(CarveGpu.FLAG, "true");
        System.setProperty(CarveGpu.FLAG_FP64, "true");
        try {
            CanyonCarverConfiguration cfg = canones();
            double[][] elip = new double[4][];
            double[][] anch = new double[4][];
            int[] coords = new int[8];
            int i = 0;
            for (int dx = 0; dx < 2; dx++) {
                for (int dz = 0; dz < 2; dz++) {
                    int cx = dx * 5 - 1;
                    int cz = dz * 3 - 1;
                    CarveGraph.Grafo g = CarveGraph.canon(cfg, 777L + i, cx, cz, MIN_Y, DEPTH,
                            Y_FIJA);
                    elip[i] = g.elipsoides();
                    anch[i] = g.anchuras();
                    coords[2 * i] = cx;
                    coords[2 * i + 1] = cz;
                    i++;
                }
            }
            long[][] gpu = CarveGpu.grafoDeLote(elip, anch, coords, MIN_Y, DEPTH);
            assertNotNull(gpu, "grafoDeLote devolvio null: " + CarveGpu.resumen());
            for (int c = 0; c < elip.length; c++) {
                long[] cpu = CarveGraph.posiciones(elip[c], anch[c], coords[2 * c],
                        coords[2 * c + 1], MIN_Y, DEPTH);
                assertArrayEquals(cpu, gpu[c], "el lote remapea mal los tuneles del chunk " + c);
            }
        } finally {
            System.clearProperty(CarveGpu.FLAG);
            System.clearProperty(CarveGpu.FLAG_FP64);
        }
    }

    /** Lote de 4x4 chunks con elipsoides distintos (posiciones con signo). (o_-) */
    private record Lote(double[] elipsoides, int[] rango, int[] coords, List<double[]> porChunk) {
    }

    private static Lote lote() {
        CaveCarverConfiguration cfg = config();
        int n = LADO * LADO;
        int[] rango = new int[n * 2];
        int[] coords = new int[n * 2];
        List<double[]> porChunk = new ArrayList<>();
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
        return new Lote(java.util.Arrays.copyOf(acumulado, dobles), rango, coords, porChunk);
    }

    @Test
    void enFp64ElKernelDevuelveLoMismoQueElOraculo() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");
        System.setProperty(CarveGpu.FLAG, "true");
        System.setProperty(CarveGpu.FLAG_FP64, "true");
        try {
            Lote lote = lote();
            long[][] gpu = CarveGpu.grafos(lote.elipsoides(), new double[0], lote.rango(),
                    lote.coords(), MIN_Y, DEPTH);
            assertNotNull(gpu, "el host GPU devolvio null (build/buffers): " + CarveGpu.resumen());

            for (int c = 0; c < lote.porChunk().size(); c++) {
                int cx = lote.coords()[2 * c];
                int cz = lote.coords()[2 * c + 1];
                long[] cpu = CarveGraph.posiciones(lote.porChunk().get(c), cx, cz, MIN_Y, DEPTH);
                assertArrayEquals(cpu, gpu[c], "chunk (" + cx + "," + cz + ") difiere del oraculo");
            }
        } finally {
            System.clearProperty(CarveGpu.FLAG);
            System.clearProperty(CarveGpu.FLAG_FP64);
        }
    }

    @Test
    void enFp32EsDeterministaYNoSeVaDelOraculo() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");
        System.setProperty(CarveGpu.FLAG, "true");
        System.clearProperty(CarveGpu.FLAG_FP64); // fp32 = default
        try {
            Lote lote = lote();
            long[][] a = CarveGpu.grafos(lote.elipsoides(), new double[0], lote.rango(),
                    lote.coords(), MIN_Y, DEPTH);
            long[][] b = CarveGpu.grafos(lote.elipsoides(), new double[0], lote.rango(),
                    lote.coords(), MIN_Y, DEPTH);
            assertNotNull(a, "el host GPU devolvio null en fp32: " + CarveGpu.resumen());
            assertNotNull(b, "segunda pasada null: " + CarveGpu.resumen());

            // (1) DETERMINISMO: dos ejecuciones identicas (lo unico que el juego necesita).
            for (int c = 0; c < a.length; c++) {
                assertArrayEquals(a[c], b[c], "fp32 no es determinista en el chunk " + c);
            }

            // (2) DIVERGENCIA acotada contra el oraculo double (bordes de elipsoide).
            long total = 0;
            long distintos = 0;
            for (int c = 0; c < a.length; c++) {
                int cx = lote.coords()[2 * c];
                int cz = lote.coords()[2 * c + 1];
                long[] cpu = CarveGraph.posiciones(lote.porChunk().get(c), cx, cz, MIN_Y, DEPTH);
                Set<Long> setCpu = new HashSet<>(cpu.length * 2);
                for (long v : cpu) {
                    setCpu.add(v);
                }
                Set<Long> setGpu = new HashSet<>(a[c].length * 2);
                for (long v : a[c]) {
                    setGpu.add(v);
                }
                for (long v : setCpu) {
                    if (!setGpu.contains(v)) {
                        distintos++;
                    }
                }
                total += setCpu.size();
            }
            double frac = total == 0 ? 0.0 : (double) distintos / (double) total;
            System.out.printf("[carve fp32] divergencia vs oraculo = %d/%d = %.4f%%%n",
                    distintos, total, frac * 100.0);
            assertTrue(frac <= COTA_FP32,
                    "fp32 diverge " + (frac * 100.0) + "% del oraculo (cota " + (COTA_FP32 * 100.0) + "%)");
        } finally {
            System.clearProperty(CarveGpu.FLAG);
        }
    }
}