// [DELTA] Organellium (2026-10-30) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.synth.ImprovedNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-30) PUERTA DE FUGA DE HANDLES NATIVOS (OpenCL).
 *
 * <p>POR QUE EXISTE: el censo de `leak_probe.ps1` solo ve bytes privados del proceso, y el censo
 * estatico de sitios `clCreate*` contra `clRelease*` cuenta LINEAS, no handles (una sola
 * liberacion en `releaseAll` suelta siete). La unica forma de afirmar "no se fuga" es contar en
 * ejecucion: cada evaluacion pide sus buffers y su kernel, y al volver tienen que estar sueltos.
 *
 * <p>QUE MIDE: la DIFERENCIA de `creados` y `liberados` antes y despues de N evaluaciones. Se
 * mide la diferencia, no el valor absoluto, porque el programa compilado se cachea a proposito
 * (1 handle vivo para siempre) y porque otros tests del mismo JVM pueden haber dejado su cuenta.
 *
 * <p>ANTI-TEST-VACIO (regla 12): se exige `creados >= 8` por via. Si el camino GPU no se ejecuta
 * (drivers, flag), el test se SALTA con `Assumptions`; si se ejecuta pero no crea handles, el
 * test FALLA: un contador en cero no es una puerta, es una alfombra. (o_-)
 */
class HandlesNativosFugaTest {

    /** Evaluaciones por via: suficiente para que la fuga se vea, barato para la bateria. (⌒‿⌒) */
    private static final int EVALS = 8;

    private static final int PUNTOS = 64;

    private static boolean gpuDisponible() {
        try {
            return OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    private static double[][] puntos(long seed) {
        Random rng = new Random(seed);
        double[][] p = new double[3][PUNTOS];
        for (int i = 0; i < PUNTOS; i++) {
            p[0][i] = rng.nextInt(-2048, 2048) + rng.nextDouble();
            p[1][i] = rng.nextInt(-64, 320) + rng.nextDouble();
            p[2][i] = rng.nextInt(-2048, 2048) + rng.nextDouble();
        }
        return p;
    }

    /**
     * [DELTA] (2026-10-30) ImprovedNoise: N evaluaciones no dejan NADA vivo.
     *
     * <p>Es la via que mas se usa del camino de ruido (una evaluacion = 5 buffers + 1 kernel), asi
     * que una fuga de 1 handle por llamada es invisible en el heap y brutal en `priv`. (o_-)
     */
    @Test
    void improvedNoiseNoDejaHandlesVivos() {
        Assumptions.assumeTrue(gpuDisponible(),
                "GPU OpenCL no disponible - Tier 2 activo, test omitido");

        RandomSource rs = new LegacyRandomSource(1024L);
        ImprovedNoise noise = new ImprovedNoise(rs);
        double[][] p = puntos(0x5EED_1234L);

        // Calentamiento: compila el programa y deja el handle cacheado FUERA de la medida.
        assertNotNull(OrganelliumGpuNoiseKernels.evalImprovedNoise(noise, p[0], p[1], p[2]),
                "la primera evaluacion debe responder por GPU (si no, la medida seria de humo)");

        long c0 = OrganelliumGpuNoiseKernels.creados.get();
        long l0 = OrganelliumGpuNoiseKernels.liberados.get();
        for (int i = 0; i < EVALS; i++) {
            assertNotNull(OrganelliumGpuNoiseKernels.evalImprovedNoise(noise, p[0], p[1], p[2]),
                    "evaluacion " + i + " devolvio null");
        }
        long dc = OrganelliumGpuNoiseKernels.creados.get() - c0;
        long dl = OrganelliumGpuNoiseKernels.liberados.get() - l0;

        assertTrue(dc >= EVALS,
                "el test no creo handles: la medida no vale (creados=" + dc + "). "
                        + "Revisar que la GPU este sirviendo de verdad. (x_x)");
        assertEquals(dc, dl, "FUGA en ImprovedNoise: cada evaluacion debe soltar sus buffers y su "
                + "kernel (creados=" + dc + " liberados=" + dl + " vivos=" + (dc - dl) + "). "
                + "Sonda: " + OrganelliumGpuNoiseKernels.sonda());
    }

    /**
     * [DELTA] (2026-10-30) PerlinNoise (octavas): idem, 7 buffers + 1 kernel por evaluacion. (o_-)
     */
    @Test
    void perlinNoiseNoDejaHandlesVivos() {
        Assumptions.assumeTrue(gpuDisponible(),
                "GPU OpenCL no disponible - Tier 2 activo, test omitido");

        RandomSource rs = new LegacyRandomSource(1024L);
        List<Double> amps = List.of(1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0);
        PerlinNoise perlin = PerlinNoise.create(rs, -(amps.size() - 1),
                new it.unimi.dsi.fastutil.doubles.DoubleArrayList(amps));
        double[][] p = puntos(0xA11CE);

        assertNotNull(OrganelliumGpuPerlinKernels.evalPerlin(perlin, p[0], p[1], p[2]),
                "la primera evaluacion debe responder por GPU (si no, la medida seria de humo)");

        long c0 = OrganelliumGpuPerlinKernels.creados.get();
        long l0 = OrganelliumGpuPerlinKernels.liberados.get();
        for (int i = 0; i < EVALS; i++) {
            assertNotNull(OrganelliumGpuPerlinKernels.evalPerlin(perlin, p[0], p[1], p[2]),
                    "evaluacion " + i + " devolvio null");
        }
        long dc = OrganelliumGpuPerlinKernels.creados.get() - c0;
        long dl = OrganelliumGpuPerlinKernels.liberados.get() - l0;

        assertTrue(dc >= EVALS,
                "el test no creo handles: la medida no vale (creados=" + dc + "). (x_x)");
        assertEquals(dc, dl, "FUGA en Perlin: cada evaluacion debe soltar sus buffers y su kernel "
                + "(creados=" + dc + " liberados=" + dl + " vivos=" + (dc - dl) + "). "
                + "Sonda: " + OrganelliumGpuPerlinKernels.sonda());
    }
}
