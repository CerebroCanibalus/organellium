// [DELTA] DEGRADADOR GEOMETRICO DINAMICO - F0 (2026-12-22) - Module: neoforge
//
// F0: MEDIR ANTES DEL PLAN. Tres preguntas, en un test aislado (sin cliente):
//   1. Cuanto cuesta muestrear el campo REAL a paso s (4, 8, 16, 32) sobre un area de
//      16x16 chunks (4x4 celdas del coral, 256x256 bloques).
//   2. Cuanto baja la geometria de UNA celda (16 chunks) al degradar el MISMO chunk por
//      paso s, y cuanto se separa su silueta contra la referencia por bloque (s=1).
//   3. Cuanto ocupa la banda lejana (RD 32..1024) a 64 B por quad.
//
// OJO: el punto 1 mide el campo cuantizado a cellH (niveles de 8 en Y, el barrido del
// tablero). El punto 2 usa la CORONA por bloque (medula real) y es la medida fina. (o_-)
//
// Sin GPU OpenCL el test se OMITE (assumeTrue), como el resto de puertas GPU. (x_x)
package team.visceral.organellium.gpu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoral;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuCorona;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuMedula;

class DegradadorF0Test {

    private static final int SEED = 1024;
    // Area de TIERRA alineada a 64 (celda del muro, (320,-192)): 256x256 = 16x16 chunks. (o_o)
    private static final int X0 = 320;
    private static final int Z0 = -192;
    private static final int LADO = 256;
    private static final int CELL_W = 4;
    private static final int CELL_H = 8;
    // 4 vertices x 16 B (formato compacto que se busca), por quad. (mu_mu)
    private static final int QUAD_BYTES = 64;
    private static final int CHUNKS_EN_AREA = (LADO / 16) * (LADO / 16);
    private static final int NINGUNA = Integer.MIN_VALUE;

    private record Mundo(RandomState estado, NoiseGeneratorSettings ajustes) {
    }

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static boolean gpuAvailable() {
        try {
            return OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    private static Mundo mundo() {
        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks
                .getDataPackRegistriesWithDimensions()
                .forEach(entry -> entry.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(Registries.NOISE, net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(Registries.DENSITY_FUNCTION,
                        net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(Registries.NOISE_SETTINGS, NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(
                Registries.NOISE_SETTINGS, ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return new Mundo(RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), SEED), settings);
    }

    /** El DFCL compila asincrono: sin calentarlo, el lote devuelve null. (x_x) */
    private static boolean calentar(net.minecraft.world.level.levelgen.NoiseRouter router) {
        var df = router.initialDensityWithoutJaggedness();
        int[] x = {0, 0};
        int[] y = {64, 68};
        int[] z = {0, 0};
        for (int i = 0; i < 400; i++) {
            if (OrganelliumCoralRuidosGpu.densidadDirecta(df, x, y, z) != null) {
                return true;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private static int columnas(int paso) {
        int w = LADO / paso;
        return w * w;
    }

    /** Superficie preliminar REAL por columna, en rejilla uniforme de paso `paso`. (^_^) */
    private static int[] medir(net.minecraft.world.level.levelgen.NoiseRouter router,
                               OrganelliumCoralRinon.Parametros params, int paso) {
        int w = LADO / paso;
        int n = w * w;
        int[] qx = new int[n];
        int[] qz = new int[n];
        int i = 0;
        for (int z = 0; z < w; z++) {
            for (int x = 0; x < w; x++) {
                qx[i] = X0 + x * paso;
                qz[i] = Z0 + z * paso;
                i++;
            }
        }
        return OrganelliumCoralRinon.nivelesDeColumnas(router, params, qx, qz, n);
    }

    /**
     * Quads de la superficie 2.5D: tapa con greedy 2D (rectangulos de igual altura) y
     * UNA pared por frontera entre vecinos con altura distinta (cota conservadora, sin
     * merge vertical). No mira block id: mide el techo GEOMETRICO. (o_-)
     */
    private static long quadsDe(int[] h, int w) {
        boolean[] usado = new boolean[w * w];
        long quads = 0;
        for (int z = 0; z < w; z++) {
            for (int x = 0; x < w; x++) {
                int idx = x + w * z;
                if (usado[idx] || h[idx] == NINGUNA) {
                    continue;
                }
                int hh = h[idx];
                int ancho = 1;
                while (x + ancho < w) {
                    int j = idx + ancho;
                    if (usado[j] || h[j] != hh) {
                        break;
                    }
                    ancho++;
                }
                int alto = 1;
                alto:
                while (z + alto < w) {
                    int base = x + w * (z + alto);
                    for (int k = 0; k < ancho; k++) {
                        int j = base + k;
                        if (usado[j] || h[j] != hh) {
                            break alto;
                        }
                    }
                    alto++;
                }
                for (int zz = 0; zz < alto; zz++) {
                    int base = x + w * (z + zz);
                    for (int k = 0; k < ancho; k++) {
                        usado[base + k] = true;
                    }
                }
                quads++;
            }
        }
        for (int z = 0; z < w; z++) {
            for (int x = 0; x < w; x++) {
                int idx = x + w * z;
                if (x + 1 < w && h[idx] != h[idx + 1]) {
                    quads++;
                }
                if (z + 1 < w && h[idx] != h[idx + w]) {
                    quads++;
                }
            }
        }
        return quads;
    }

    /**
     * Alturas POR BLOQUE de una celda del coral (16 chunks): lattice real -> medula ->
     * corona. Reutiliza la cadena del juego sin pasar por el productor ni por las reglas
     * de superficie (la piel no cambia el techo de la columna). Devuelve y de MUNDO, o
     * NINGUNA si la columna no tiene superficie. (o_o)
     */
    private static synchronized int[] alturasDeLaCelda() {
        if (ALTURAS != null) {
            return ALTURAS;
        }
        var m = mundo();
        Assumptions.assumeTrue(calentar(m.estado().router()), "el DFCL no compilo");
        var params = OrganelliumCoralRinon.parametros(m.ajustes());
        int minYCell = params.minY() / CELL_H;
        int celdasY = params.altura() / CELL_H;
        var celda = new OrganelliumCoral.Cell(X0, Z0, minYCell, CELL_W, CELL_H, celdasY);
        var tree = m.estado().router().finalDensity();
        var compiled = OrganelliumDfClCompiler.compileSlots(tree, celda.slotParams());
        assertNotNull(compiled, "el arbol no compilo en slots");
        int nFillers = compiled.fillerOrder.size();
        int nx = celda.nx();
        int ny = celda.ny();
        int nz = celda.nz();
        int latSize = celda.latSize();
        int yBase = minYCell * CELL_H;
        int[] xs = new int[latSize];
        int[] ys = new int[latSize];
        int[] zs = new int[latSize];
        int q = 0;
        for (int j = 0; j < ny; j++) {
            for (int k = 0; k < nz; k++) {
                for (int ii = 0; ii < nx; ii++) {
                    xs[q] = X0 + ii * CELL_W;
                    ys[q] = yBase + j * CELL_H;
                    zs[q] = Z0 + k * CELL_W;
                    q++;
                }
            }
        }
        long t0 = System.nanoTime();
        float[] packed = new float[nFillers * latSize];
        for (int f = 0; f < nFillers; f++) {
            var filler = compiled.fillerOrder.get(f);
            // El build del DFCL es asincrono: se insiste hasta que el programa este. (x_x)
            double[] v = null;
            long limite = System.nanoTime() + 30_000_000_000L;
            while (v == null && System.nanoTime() < limite) {
                v = OrganelliumCoralRuidosGpu.densidadDirecta(filler, xs, ys, zs);
                if (v == null) {
                    try {
                        Thread.sleep(25);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            assertNotNull(v, "lattice nulo del filler " + f);
            for (int i = 0; i < latSize; i++) {
                packed[f * latSize + i] = (float) v[i];
            }
        }
        long t1 = System.nanoTime();
        // Segunda pasada: coste EN REGIMEN (sin compilado del driver de por medio). (o_-)
        for (int f = 0; f < nFillers; f++) {
            double[] v = OrganelliumCoralRuidosGpu.densidadDirecta(compiled.fillerOrder.get(f),
                    xs, ys, zs);
            assertNotNull(v, "lattice nulo en regimen, filler " + f);
            for (int i = 0; i < latSize; i++) {
                float a = (float) v[i];
                assertTrue(a == packed[f * latSize + i],
                        "dos pasadas del mismo lattice difieren en " + i); // (o_-)
            }
        }
        long t1b = System.nanoTime();
        var medula = OrganelliumGpuMedula.compartida(compiled, celda.slotParams());
        float[] campo = medula.upsample(packed, nFillers, latSize, celda.nBlocks());
        assertNotNull(campo, "la medula devolvio null");
        long t2 = System.nanoTime();
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        int[] local = new int[bx * bz];
        OrganelliumGpuCorona.calcular(OrganelliumGpuDevice.get(), campo, null,
                bx, by, bz, 0.0, local);
        long t3 = System.nanoTime();
        int[] out = new int[bx * bz];
        int validas = 0;
        for (int i = 0; i < out.length; i++) {
            if (local[i] < 0) {
                out[i] = NINGUNA;
            } else {
                out[i] = yBase + local[i];
                validas++;
            }
        }
        System.out.printf(
                "[f0] CELDA coste ms latiz=%.1f latiz_regimen=%.1f upsample=%.1f corona=%.1f "
                        + "total=%.1f fillers=%d lat=%dx%dx%d columnas=%d validas=%d%n",
                (t1 - t0) / 1e6, (t1b - t1) / 1e6, (t2 - t1b) / 1e6, (t3 - t2) / 1e6,
                (t3 - t0) / 1e6,
                nFillers, nx, ny, nz, bx * bz, validas);
        assertTrue(validas > 0, "ninguna columna con superficie en la celda de la prueba");
        ALTURAS = out;
        return ALTURAS;
    }

    private static int[] ALTURAS;

    private static final int CELDA_W = 64;

    /**
     * Agrega la referencia por bloque a paso `paso`: `max` = max sobre la huella (celda
     * como bloque dominante/techo), `!max` = muestra en la esquina (campo barato). (o_-)
     */
    private static int[] agregar(int[] ref, int wRef, int paso, boolean max) {
        int w = wRef / paso;
        int[] out = new int[w * w];
        for (int z = 0; z < w; z++) {
            for (int x = 0; x < w; x++) {
                int h;
                if (max) {
                    h = NINGUNA;
                    for (int dz = 0; dz < paso; dz++) {
                        for (int dx = 0; dx < paso; dx++) {
                            int v = ref[(x * paso + dx) + wRef * (z * paso + dz)];
                            if (v != NINGUNA && (h == NINGUNA || v > h)) {
                                h = v;
                            }
                        }
                    }
                } else {
                    h = ref[(x * paso) + wRef * (z * paso)];
                }
                out[x + w * z] = h;
            }
        }
        return out;
    }

    /** Error de silueta: por cada columna fina, la altura agregada menos la suya. (mu_mu) */
    private static double[] errorDeSilueta(int[] agg, int wAgg, int[] ref, int wRef, int paso) {
        long n = 0;
        double sumaAbs = 0;
        int maxAbs = 0;
        long bajan = 0;
        long suben = 0;
        for (int z = 0; z < wRef; z++) {
            for (int x = 0; x < wRef; x++) {
                int vf = ref[x + wRef * z];
                if (vf == NINGUNA) {
                    continue;
                }
                int vc = agg[(x / paso) + wAgg * (z / paso)];
                if (vc == NINGUNA) {
                    bajan++;
                    n++;
                    continue;
                }
                int d = vc - vf;
                if (d < 0) {
                    bajan++;
                } else if (d > 0) {
                    suben++;
                }
                int ad = Math.abs(d);
                sumaAbs += ad;
                if (ad > maxAbs) {
                    maxAbs = ad;
                }
                n++;
            }
        }
        return new double[]{n == 0 ? 0 : sumaAbs / n, maxAbs,
                n == 0 ? 0 : 100.0 * bajan / n, n == 0 ? 0 : 100.0 * suben / n, n};
    }

    /** Tapa de cuatro caras del chunk que no cambian el techo: se ignora a proposito. (o_-) */
    private static double quadsPorChunk(int[] h, int w) {
        return (double) quadsDe(h, w) / (CELDA_W * CELDA_W / 256.0);
    }

    @ParameterizedTest
    @CsvSource({"4", "8", "16", "32"})
    void costeDeMuestrearElCampoPorPaso(int paso) {
        Assumptions.assumeTrue(gpuAvailable(), "sin GPU OpenCL: F0 no aplica");
        var m = mundo();
        Assumptions.assumeTrue(calentar(m.estado().router()), "el DFCL no compilo");
        var params = OrganelliumCoralRinon.parametros(m.ajustes());

        int[] cal = medir(m.estado().router(), params, paso);
        assertNotNull(cal, "el lote de columnas devolvio null en paso=" + paso);

        long[] ns = new long[9];
        int[] primera = null;
        int[] segunda = null;
        for (int r = 0; r < ns.length; r++) {
            long t0 = System.nanoTime();
            int[] out = medir(m.estado().router(), params, paso);
            long dt = System.nanoTime() - t0;
            assertNotNull(out, "lote null en repeticion " + r);
            if (r == 0) {
                primera = out;
            }
            if (r == 1) {
                segunda = out;
            }
            ns[r] = dt;
        }
        assertArrayEquals(primera, segunda, "dos corridas del mismo paso tienen que dar lo mismo");
        Arrays.sort(ns);
        int validas = 0;
        for (int v : primera) {
            if (v != Integer.MAX_VALUE) {
                validas++;
            }
        }
        assertTrue(validas > 0, "ninguna columna con superficie: la escena no prueba nada");
        double usCol = ns[0] / 1000.0 / columnas(paso);
        double msMed = ns[ns.length / 2] / 1_000_000.0;
        System.out.printf(
                "[f0] COSTE paso=%d columnas=%d validas=%d ms_min=%.3f ms_med=%.3f us_col=%.2f%n",
                paso, columnas(paso), validas, ns[0] / 1_000_000.0, msMed, usCol);
    }

    @ParameterizedTest
    @CsvSource({"1", "2", "4", "8", "16", "32"})
    void geometriaDelChunkDegradadoPorPaso(int paso) {
        Assumptions.assumeTrue(gpuAvailable(), "sin GPU OpenCL: F0 no aplica");
        int[] ref = alturasDeLaCelda();
        int wRef = CELDA_W;
        int w = wRef / paso;
        int[] aggMax = agregar(ref, wRef, paso, true);
        int[] aggMuestra = agregar(ref, wRef, paso, false);
        double[] errMax = errorDeSilueta(aggMax, w, ref, wRef, paso);
        double[] errMuestra = errorDeSilueta(aggMuestra, w, ref, wRef, paso);
        double qMuestra = quadsPorChunk(aggMuestra, w);
        double qMax = quadsPorChunk(aggMax, w);
        System.out.printf(
                "[f0] CHUNK paso=%d celdas=%d quads_chunk: muestra=%.1f max=%.1f "
                        + "KB_chunk=%.2f | silueta muestra: abs=%.2f maxB=%.0f baja=%.1f%% "
                        + "sube=%.1f%% | silueta max: abs=%.2f maxB=%.0f baja=%.1f%% sube=%.1f%%%n",
                paso, w * w, qMuestra, qMax,
                Math.min(qMuestra, qMax) * QUAD_BYTES / 1024.0,
                errMuestra[0], errMuestra[1], errMuestra[2], errMuestra[3],
                errMax[0], errMax[1], errMax[2], errMax[3]);
        assertTrue(errMax[4] == errMuestra[4], "las dos reglas cubren las mismas columnas");
        assertTrue(qMax > 0, "la malla degradada no puede ser vacia");
        if (paso >= 2) {
            double qRef = quadsPorChunk(ref, wRef);
            assertTrue(qMax <= qRef * 1.05, "degradar no deberia sumar quads: " + qMax
                    + " vs referencia " + qRef);
        }
    }

    @Test
    void bandaLejanaEnBytesConPresupuesto() {
        Assumptions.assumeTrue(gpuAvailable(), "sin GPU OpenCL: F0 no aplica");
        int[] ref = alturasDeLaCelda();
        int wRef = CELDA_W;
        int[] pasos = {2, 4, 8, 16, 32};
        double[] quadsChunk = new double[pasos.length];
        for (int i = 0; i < pasos.length; i++) {
            int w = wRef / pasos[i];
            int[] agg = agregar(ref, wRef, pasos[i], true);
            quadsChunk[i] = quadsPorChunk(agg, w);
        }
        // Anillos en bloques: paso elegido por error 1.5 px a 1080p/70 FOV
        // (s * 771 / distancia <= 1.5 => s <= distancia / 514). (o_o)
        int[][] anillos = {
                {512, 1024, 0},      // RD 32..64 -> s<=2 (se cobra s=2)
                {1024, 2048, 1},     // RD 64..128 -> s<=4
                {2048, 4096, 2},     // RD 128..256 -> s<=8
                {4096, 8192, 3},     // RD 256..512 -> s<=16
                {8192, 16384, 4},    // RD 512..1024 -> s<=32
        };
        double totalMB = 0;
        for (int[] r : anillos) {
            double area = Math.PI * ((double) r[1] * r[1] - (double) r[0] * r[0]);
            double chunks = area / 256.0;
            double q = quadsChunk[r[2]];
            double mb = chunks * q * QUAD_BYTES / (1024.0 * 1024.0);
            totalMB += mb;
            System.out.printf(
                    "[f0] BANDA bloques=%d..%d paso=%d chunks=%.0f quads_chunk=%.1f MB=%.1f%n",
                    r[0], r[1], pasos[r[2]], chunks, q, mb);
        }
        System.out.printf("[f0] TOTAL hasta RD 1024 (16384 bloques): %.1f MB%n", totalMB);
        assertTrue(totalMB > 0 && totalMB < 4096.0,
                "la banda hasta RD 1024 no deberia pasar de 4 GB con 64 B/quad: " + totalMB);
    }
}
