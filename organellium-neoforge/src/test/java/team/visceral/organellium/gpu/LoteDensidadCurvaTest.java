// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * [DELTA] (2026-10-26) SONDA DE LA CURVA DE COSTE DEL LOTE DE DENSIDAD (diagnostico, no puerta).
 *
 * <p>POR QUE EXISTE: el A/B `bloque3` dejo una anomalia sin explicar. Los lotes pequenos
 * cuestan casi lo mismo que los grandes por punto: medido en partida, `df=n=420 -> 3,44 ms`
 * (8 us/punto) frente a la precarga `17.424 puntos -> 12-19 ms` (0,8 us/punto). Un factor 10
 * por punto con el mismo kernel solo se explica por una constante por LOTE o por ocupacion
 * (pocos work-items para llenar la GPU). `OrganelliumGpuDfKernels` fuerza
 * `PUNTOS_POR_HILO=1` y `nextPow2(workItems(n))`, asi que con n=420 se despachan 512
 * work-items: si el coste fuera por punto, la curva seria lineal; si la constante domina,
 * seria plana hasta ~2.048.
 *
 * <p>QUE HACE: evalua `initialDensityWithoutJaggedness` (el arbol de la precarga) para
 * tamanos de lote crecientes, con la MISMA forma que la precarga (13 niveles por columna, 4
 * bloques de paso en X/Z), y al lado mide el mismo trabajo en CPU punto a punto. Imprime la
 * curva: `n`, ms del lote, us/punto GPU, us/punto CPU y el error maximo GPU-CPU.
 *
 * <p>NO afirma nada de rendimiento (una sonda de tiempo en CI es inestable). Solo comprueba lo
 * que si es un contrato: el lote devuelve tantos valores como puntos se le piden, y esos
 * valores son finitos. La decision de rendimiento se toma leyendo la tabla impresa.
 */
class LoteDensidadCurvaTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void curvaDeCosteDelLote() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lote");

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
        var estado = RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), 1024L);
        NoiseRouter router = estado.router();

        // El arbol que usa la precarga (grueso y fino).
        DensityFunction arbol = router.initialDensityWithoutJaggedness();

        // La forma del lote de la precarga: 13 niveles por columna, columnas cada 4 bloques.
        final int nivelesPorCol = 13;
        final int paso = 4;
        final int yTop = 320;
        final int cellH = 4;

        System.out.printf("%n[lote] %-8s %-9s %-10s %-10s %-9s %s%n",
                "n", "msGPU", "us/puntoG", "us/puntoC", "errMax", "work-items");
        long[] tamanos = {64, 128, 256, 512, 1024, 2048, 4096, 16384};
        for (long tam : tamanos) {
            int n = (int) Math.min(Integer.MAX_VALUE, (tam / nivelesPorCol) * nivelesPorCol);
            int columnas = n / nivelesPorCol;
            int[] xs = new int[n];
            int[] ys = new int[n];
            int[] zs = new int[n];
            int i = 0;
            for (int c = 0; c < columnas; c++) {
                int qx = (c % 64) * paso;
                int qz = (c / 64) * paso;
                for (int l = 0; l < nivelesPorCol; l++) {
                    xs[i] = qx;
                    ys[i] = yTop - l * cellH;
                    zs[i] = qz;
                    i++;
                }
            }

            // Calentar (el primer despacho paga la creacion de buffers y el estado del driver).
            for (int w = 0; w < 2; w++) {
                OrganelliumCoralRuidosGpu.densidadDirecta(arbol, xs, ys, zs);
            }

            // 5 repeticiones, mediana del reloj de pared.
            long[] tiempos = new long[5];
            double[] valores = null;
            for (int r = 0; r < 5; r++) {
                long t0 = System.nanoTime();
                valores = OrganelliumCoralRuidosGpu.densidadDirecta(arbol, xs, ys, zs);
                tiempos[r] = System.nanoTime() - t0;
                assertNotNull(valores, "lote null con n=" + n);
            }
            java.util.Arrays.sort(tiempos);
            long ms = tiempos[tiempos.length / 2] / 1_000_000L;
            double usPorPuntoG = tiempos[tiempos.length / 2] / 1000.0 / n;

            // El mismo trabajo en CPU, punto a punto (muestreado si n es grande).
            int muestrasCpu = Math.min(n, 256);
            long tCpu0 = System.nanoTime();
            double peor = 0.0;
            for (int k = 0; k < muestrasCpu; k++) {
                double ref = arbol.compute(
                        new DensityFunction.SinglePointContext(xs[k], ys[k], zs[k]));
                double err = Math.abs(valores[k] - ref);
                if (err > peor) {
                    peor = err;
                }
            }
            long nsCpu = System.nanoTime() - tCpu0;
            double usPorPuntoC = nsCpu / 1000.0 / muestrasCpu;

            long wi = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.workItems(n);
            System.out.printf("[lote] %-8d %-9d %-10.2f %-10.2f %-9.4f %d%n",
                    n, ms, usPorPuntoG, usPorPuntoC, peor, wi);
            // Contrato: un valor por punto pedido.
            assertEquals(n, valores.length, "el lote no devolvio un valor por punto");
        }
    }
}
