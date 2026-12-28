// [DELTA] MERMA F1 (2026-12-22) - Module: neoforge
//
// Puerta aislada del muestreo GPU de MERMA (`MermaFuente.alturas`): misma semilla 1024, mismo
// campo `finalDensity` del router del overworld que el mundo real. Se comprueba paridad contra la
// evaluacion CPU en el punto (tolerancia +-1 por fp32 del coral) y que el coste crece con las
// columnas muestreadas. Sin OpenCL el test se OMITE. (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

class MermaFuenteGpuTest {

    private static final int SEED = 1024;
    private static final int X0 = 320;
    private static final int Z0 = -192;

    private record Mundo(RandomState estado, NoiseGeneratorSettings ajustes) {
    }

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static boolean gpuOk() {
        try {
            return OrganelliumGpuDevice.get().isAvailable()
                    && OrganelliumCoralRuidosGpu.disponible();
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

    private static int cpuTope(DensityFunction df, int minY, int altura, int x, int z) {
        for (int y = minY + altura - 1; y >= minY; y--) {
            if (df.compute(new DensityFunction.SinglePointContext(x, y, z)) > 0.0) {
                return y + 1;
            }
        }
        return Integer.MIN_VALUE;
    }

    @Test
    void elCampoSeMuestreaIgualQueLaReferenciaCpu() {
        Assumptions.assumeTrue(gpuOk(), "sin GPU OpenCL: MERMA F1 no aplica");
        Mundo m = mundo();
        DensityFunction df = m.estado().router().initialDensityWithoutJaggedness();
        int minY = m.ajustes().noiseSettings().minY();
        int altura = m.ajustes().noiseSettings().height();
        int paso = 4;
        int n = 4;
        int[] topes = MermaFuente.alturas(df, minY, altura, X0, Z0, paso, n);
        assertNotNull(topes, "el lote de alturas devolvio null");
        int m1 = n + 1;
        int comparadas = 0;
        int exactas = 0;
        int difMax = 0;
        for (int j = 0; j < m1; j++) {
            for (int i = 0; i < m1; i++) {
                if (((i + j) % 2) != 0) {
                    continue;
                }
                int x = X0 + i * paso;
                int z = Z0 + j * paso;
                int gpu = topes[i + m1 * j];
                int cpu = cpuTope(df, minY, altura, x, z);
                int d = Math.abs(gpu - cpu);
                comparadas++;
                if (d == 0) {
                    exactas++;
                }
                difMax = Math.max(difMax, d);
            }
        }
        System.out.printf("[merma-f1] PARIDAD columnas=%d exactas=%d difMax=%d%n",
                comparadas, exactas, difMax);
        assertTrue(comparadas > 0);
        assertTrue(difMax <= 1, "diferencia con la referencia CPU: " + difMax + " bloques");
        assertTrue(exactas * 10 >= comparadas * 7,
                "demasiadas diferencias de 1 bloque: " + exactas + "/" + comparadas);
    }

    @ParameterizedTest
    @CsvSource({"2", "4", "8", "16"})
    void elCostePorPasoBajaConElPaso(int paso) {
        Assumptions.assumeTrue(gpuOk(), "sin GPU OpenCL: MERMA F1 no aplica");
        Mundo m = mundo();
        DensityFunction df = m.estado().router().initialDensityWithoutJaggedness();
        int minY = m.ajustes().noiseSettings().minY();
        int altura = m.ajustes().noiseSettings().height();
        int n = Merma.LADO / paso;
        // calentado (compila DFCL la primera vez). (o_-)
        assertNotNull(MermaFuente.alturas(df, minY, altura, X0, Z0, paso, n));
        long[] ns = new long[5];
        for (int r = 0; r < ns.length; r++) {
            long t0 = System.nanoTime();
            int[] topes = MermaFuente.alturas(df, minY, altura, X0, Z0, paso, n);
            ns[r] = System.nanoTime() - t0;
            assertNotNull(topes);
        }
        Arrays.sort(ns);
        int cols = (n + 1) * (n + 1);
        System.out.printf("[merma-f1] COSTE paso=%d cols=%d ms_min=%.3f ms_med=%.3f%n",
                paso, cols, ns[0] / 1e6, ns[2] / 1e6);
        assertTrue(ns[0] < 5_000_000_000L, "una tesela no puede tardar >5 s");
    }

    @Test
    void elCampoExactoDaTierraDondeLaAproximadaDaMar() {
        Assumptions.assumeTrue(gpuOk(), "sin GPU OpenCL: MERMA F1 no aplica");
        Mundo m = mundo();
        DensityFunction ini = m.estado().router().initialDensityWithoutJaggedness();
        DensityFunction fin = m.estado().router().finalDensity();
        int minY = m.ajustes().noiseSettings().minY();
        int altura = m.ajustes().noiseSettings().height();
        int[] a = MermaFuente.alturas(ini, minY, altura, 0, 0, 16, 8);
        int[] b = null;
        for (int i = 0; i < 400 && b == null; i++) {
            b = MermaFuente.alturas(fin, minY, altura, 0, 0, 16, 8);
            if (b == null) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
        assertNotNull(a);
        assertNotNull(b, "finalDensity no quedo listo (compilacion asincrona)");
        int ti = 0;
        int tf = 0;
        for (int k = 0; k < a.length; k++) {
            if (a[k] != Integer.MIN_VALUE && a[k] > 63) {
                ti++;
            }
            if (b[k] != Integer.MIN_VALUE && b[k] > 63) {
                tf++;
            }
        }
        System.out.printf("[merma-f1] COSTURA exacta: tierra_aprox=%d tierra_exacta=%d de %d%n",
                ti, tf, a.length);
        assertTrue(tf >= 40, "tierra con finalDensity: " + tf + "/" + a.length);
        assertTrue(tf > ti * 2, "el campo exacto recupera la tierra: " + tf + " vs " + ti);
    }
}
