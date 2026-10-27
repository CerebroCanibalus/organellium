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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) PUERTA DE LA FASE 2 (mitad): los 5 ruidos del acuifero evaluados en
 * lote GPU coinciden con vanilla (punto a punto). La decision de lava (misma booleana) es
 * la puerta dura: un flip ahi es un lago donde no toca.
 */
class HojasGpuTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void loteGpuDaLoMismoQueVanilla() {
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

        // Puntos 3D con negativos y altura extrema (los que mas sufren redondeos).
        int n = 2048;
        int[] xs = new int[n];
        int[] ys = new int[n];
        int[] zs = new int[n];
        for (int k = 0; k < n; k++) {
            xs[k] = 128 + (k % 64) * 4 - 300;
            ys[k] = -64 + (k / 64) * 12;
            zs[k] = (k * 13) % 192 - 96;
        }
        DensityFunction[] dfs = {
                router.erosion(), router.depth(), router.fluidLevelFloodednessNoise(),
                router.fluidLevelSpreadNoise(), router.lavaNoise()};
        String[] nombres = {"erosion", "depth", "floodedness", "spread", "lava"};
        double peorGlobal = 0.0;
        for (int f = 0; f < dfs.length; f++) {
            double[] gpu = OrganelliumCoralRuidosGpu.densidad(dfs[f], xs, ys, zs);
            assertNotNull(gpu, "lote null para " + nombres[f]);
            double peor = 0.0;
            int flipsLava = 0;
            for (int k = 0; k < n; k++) {
                double ref = dfs[f].compute(
                        new DensityFunction.SinglePointContext(xs[k], ys[k], zs[k]));
                double err = Math.abs(gpu[k] - ref);
                if (err > peor) {
                    peor = err;
                }
                if (f == 4) {
                    boolean a = Math.abs(gpu[k]) > 0.3;
                    boolean b = Math.abs(ref) > 0.3;
                    if (a != b) {
                        flipsLava++;
                    }
                }
            }
            System.out.printf("[hojas] %s: maxErr=%.6f flipsLava=%d%n",
                    nombres[f], peor, flipsLava);
            if (peor > peorGlobal) {
                peorGlobal = peor;
            }
            if (f == 4) {
                assertEquals(0, flipsLava, "la decision de lava cambio en GPU: lago donde no toca");
            }
        }
        System.out.printf("[hojas] PEOR=%.6f%n", peorGlobal);
        assertTrue(peorGlobal <= 0.01, "ruido GPU fuera de tolerancia: " + peorGlobal);
    }

    /**
     * [DELTA] (2026-10-26) PUERTA DEL LOTE DE CELDA (piezas 2-4): los 5 ruidos del acuifero, cada
     * uno con SU conjunto de puntos, en UN drenaje con buffers de la arena.
     *
     * <p>POR QUE ESTA PUERTA: el lote de celda cambia como se evaluan las 5 hojas (3 drenajes -> 1)
     * y reutiliza buffers entre llamadas. Un error de arena o de alineacion devuelve valores de
     * OTRO lote: terreno con ruido cambiado, sin crash. Se compara contra vanilla punto a punto,
     * con los mismos puntos que la partida (13 niveles por columna, spread/lava con su mallado).
     */
    @Test
    void loteDeCeldaDaLoMismo() {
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

        // Tres mallados distintos, como en la partida: erosion/depth/flood comparten puntos,
        // spread y lava van muestreados a otra escala.
        int n = 256;
        int[] mx = new int[n];
        int[] my = new int[n];
        int[] mz = new int[n];
        int[] sx = new int[n];
        int[] sy = new int[n];
        int[] sz = new int[n];
        int[] lx = new int[n];
        int[] ly = new int[n];
        int[] lz = new int[n];
        for (int k = 0; k < n; k++) {
            int x = (k % 16) * 4 - 128;
            int y = -64 + (k / 16) * 8;
            int z = (k % 7) * 8 - 32;
            mx[k] = x;
            my[k] = y;
            mz[k] = z;
            sx[k] = Math.floorDiv(x, 16);
            sy[k] = Math.floorDiv(y, 40);
            sz[k] = Math.floorDiv(z, 16);
            lx[k] = Math.floorDiv(x, 64);
            ly[k] = Math.floorDiv(y, 40);
            lz[k] = Math.floorDiv(z, 64);
        }
        var dfs = java.util.Arrays.asList(router.erosion(), router.depth(),
                router.fluidLevelFloodednessNoise(), router.fluidLevelSpreadNoise(),
                router.lavaNoise());
        var xss = java.util.Arrays.asList(mx, mx, mx, sx, lx);
        var yss = java.util.Arrays.asList(my, my, my, sy, ly);
        var zss = java.util.Arrays.asList(mz, mz, mz, sz, lz);

        // Dos llamadas seguidas: la segunda EJERCITA LA ARENA (buffers reciclados). Si la arena
        // devolviera un buffer de otro lote o sucio, la segunda salida cambiaria.
        var una = team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu
                .lotes(dfs, xss, yss, zss);
        assertNotNull(una, "el lote de celda devolvio null");
        assertEquals(5, una.size(), "faltan ruidos en el lote de celda");
        var dos = team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu
                .lotes(dfs, xss, yss, zss);
        assertNotNull(dos, "la segunda llamada devolvio null (arena)");

        String[] nombres = {"erosion", "depth", "floodedness", "spread", "lava"};
        double peorGlobal = 0.0;
        double peorArena = 0.0;
        for (int f = 0; f < 5; f++) {
            int[] xs = xss.get(f);
            int[] ys = yss.get(f);
            int[] zs = zss.get(f);
            double peor = 0.0;
            for (int k = 0; k < n; k++) {
                double ref = dfs.get(f).compute(
                        new DensityFunction.SinglePointContext(xs[k], ys[k], zs[k]));
                double err = Math.abs(una.get(f)[k] - ref);
                if (err > peor) {
                    peor = err;
                }
                double errArena = Math.abs(dos.get(f)[k] - una.get(f)[k]);
                if (errArena > peorArena) {
                    peorArena = errArena;
                }
            }
            System.out.printf("[hojas] lote %s: maxErr=%.6f%n", nombres[f], peor);
            if (peor > peorGlobal) {
                peorGlobal = peor;
            }
        }
        System.out.printf("[hojas] lote de celda PEOR=%.6f | arena (2a llamada vs 1a)=%.9f%n",
                peorGlobal, peorArena);
        // La arena no puede cambiar NI UN BIT entre llamadas identicas (mismo device, misma
        // secuencia): si cambia, se esta reutilizando un buffer que aun tenia datos.
        assertEquals(0.0, peorArena, "la arena devolvio valores distintos en la 2a llamada");
        assertTrue(peorGlobal <= 0.01, "lote de celda fuera de tolerancia: " + peorGlobal);
    }
}
