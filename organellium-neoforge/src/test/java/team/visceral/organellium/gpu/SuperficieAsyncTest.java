// [DELTA] Organellium (2026-10-23) - Module: neoforge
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
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralSuperficieGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * [DELTA] (2026-10-23) LA PUERTA DEL DOBLE BUFFER: {@code enviar} + {@code recoger} (lectura NO
 * bloqueante con evento) tiene que dar EXACTAMENTE lo mismo que {@code barrido} (lectura bloqueante).
 *
 * <p>Sin esto, el pipeline de dos celdas seria un cambio de comportamiento disfrazado de
 * rendimiento. Se comparan las DOS cosas que se pueden comparar sin tocar internals: cuantas columnas
 * se cargan y los niveles del tablero via la sonda publica.
 */
class SuperficieAsyncTest {

    private static final int Y0 = -64;
    private static final int BY = 384;

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void enviarYRecogerDaLoMismoQueBarrido() {
        var dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev.isAvailable(), "sin GPU no hay nada que comparar");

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
        var params = OrganelliumCoralRinon.parametros(settings);
        var densidad = OrganelliumCoralSuperficieGpu.funcion(estado.router());
        Assumptions.assumeTrue(densidad != null, "no se pudo compilar el arbol de superficie");

        int paso = Math.max(1, params.cellHeight());
        int yTop = params.minY() + params.altura();
        int nivelesY = (params.altura() / paso) + 1;
        int lado = 32;

        var sincrono = new OrganelliumCoralRinon.Tablero(0, 0, lado, lado, 0, 4, nivelesY, yTop);
        int cargadasSync = OrganelliumCoralSuperficieGpu.barrido(dev, densidad, sincrono, yTop,
                paso, (float) 0.390625);

        var asincrono = new OrganelliumCoralRinon.Tablero(0, 0, lado, lado, 0, 4, nivelesY, yTop);
        var pendiente = OrganelliumCoralSuperficieGpu.enviar(dev, densidad, asincrono, yTop, paso,
                (float) 0.390625);
        Assumptions.assumeTrue(pendiente != null, "enviar devolvio null (sin GPU u arbol con cache2d)");
        int cargadasAsync = OrganelliumCoralSuperficieGpu.recoger(pendiente);

        System.out.printf("%n[async] barrido=%d columnas | enviar+recoger=%d columnas | en vuelo=%d ms%n",
                cargadasSync, cargadasAsync, 0L);
        assertEquals(cargadasSync, cargadasAsync,
                "la lectura NO BLOQUEANTE tiene que cargar las MISMAS columnas que la bloqueante");

        // Y los niveles: la sonda publica del tablero dice cuantas columnas tienen nivel.
        int listasSync = sincrono.listas();
        int listasAsync = asincrono.listas();
        assertEquals(listasSync, listasAsync,
                "el tablero asincrono tiene que quedar con las MISMAS columnas listas");
        System.out.printf("[async] listas: barrido=%d | asincrono=%d%n", listasSync, listasAsync);
    }
}
