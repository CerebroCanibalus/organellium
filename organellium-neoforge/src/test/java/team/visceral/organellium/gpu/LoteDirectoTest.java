// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.gpu;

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

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * [DELTA] (2026-10-26) PUERTA DE LA FASE 1a: la via directa da BIT-IDENTICOS a la del
 * despachador (mismo kernel, mismos inputs, misma cola in-order). Si esto falla, la via
 * directa no puede entrar (el cambio seria de valores, no de tiempos).
 */
class LoteDirectoTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void directaDaLoMismoQueDespachador() {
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

        // Puntos con y NEGATIVA y borde (los que mas sufren con redondeos de coordenadas).
        int n = 4096;
        int[] xs = new int[n];
        int[] ys = new int[n];
        int[] zs = new int[n];
        for (int k = 0; k < n; k++) {
            xs[k] = 128 + (k % 64) * 4 - 200;
            ys[k] = -64 + (k / 64) * 8;
            zs[k] = (k * 7) % 128 - 64;
        }
        var df = estado.router().initialDensityWithoutJaggedness();

        double[] porDespachador =
                OrganelliumCoralRuidosGpu.densidad(df, xs, ys, zs);
        double[] porDirecta =
                OrganelliumCoralRuidosGpu.densidadDirecta(df, xs, ys, zs);
        assertNotNull(porDespachador, "el despachador devolvio null en el test");
        assertNotNull(porDirecta, "la via directa devolvio null en el test");
        assertArrayEquals(porDespachador, porDirecta,
                "la via directa tiene que dar BIT-IDENTICOS al despachador");
        System.out.printf("%n[lote] directa==despachador en %d puntos (exacto)%n", n);

        // Y el flag DIRECTO existe y se puede alternar (los tests lo usan).
        boolean antes = OrganelliumCoralRuidosGpu.DIRECTO;
        OrganelliumCoralRuidosGpu.DIRECTO = !antes;
        OrganelliumCoralRuidosGpu.DIRECTO = antes;
        var params = OrganelliumCoralRinon.parametros(settings);
        Assumptions.assumeTrue(params != null, "parametros del rinon");
    }
}
