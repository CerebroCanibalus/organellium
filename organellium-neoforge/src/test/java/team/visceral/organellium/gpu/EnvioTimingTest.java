// [DELTA] Organellium (2026-10-24) - Module: neoforge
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

/**
 * [DELTA] (2026-10-24) EL CRONOMETRO DEL SUB-MISTERIO (diagnostico, no puerta).
 *
 * <p>En produccion `enviar` mide 30 s estables por celda y el codigo no tiene nada que pueda
 * tardar eso (funcion cacheada, programa compilado una vez, buffers de 4 KB, enqueues async).
 * Este test corre las CUATRO piezas por separado contra el router real del overworld y dice
 * cual es la lenta: funcion (compilado Java) | barrido (el kernel, bloqueante) | enviar
 * (encolado) | recoger (la espera). Si aqui todo es rapido, los 30 s son contencion en el
 * juego (la cola compartida con FastNoise), no el kernel.
 */
class EnvioTimingTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void tiemposDeFuncionBarridoEnviarRecoger() {
        var dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev.isAvailable(), "sin GPU no hay nada que cronometrar");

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

        int paso = Math.max(1, params.cellHeight());
        int yTop = params.minY() + params.altura();
        int nivelesY = (params.altura() / paso) + 1;
        int lado = 32;
        float umbral = (float) 0.390625;

        long t0 = System.nanoTime();
        var densidad = OrganelliumCoralSuperficieGpu.funcion(estado.router());
        long t1 = System.nanoTime();
        Assumptions.assumeTrue(densidad != null, "no se pudo compilar el arbol de superficie");

        var sincrono = new OrganelliumCoralRinon.Tablero(0, 0, lado, lado, 0, 4, nivelesY, yTop);
        int cargadasSync = OrganelliumCoralSuperficieGpu.barrido(dev, densidad, sincrono, yTop,
                paso, umbral);
        long t2 = System.nanoTime();

        var asincrono = new OrganelliumCoralRinon.Tablero(0, 0, lado, lado, 0, 4, nivelesY, yTop);
        var pendiente = OrganelliumCoralSuperficieGpu.enviar(dev, densidad, asincrono, yTop, paso,
                umbral);
        long t3 = System.nanoTime();
        Assumptions.assumeTrue(pendiente != null, "enviar devolvio null");
        int cargadasAsync = OrganelliumCoralSuperficieGpu.recoger(pendiente);
        long t4 = System.nanoTime();

        System.out.printf("%n[tiempos] funcion=%dms barrido=%dms(%d col) enviar=%dms recoger=%dms(%d col)%n",
                (t1 - t0) / 1_000_000L, (t2 - t1) / 1_000_000L, cargadasSync,
                (t3 - t2) / 1_000_000L, (t4 - t3) / 1_000_000L, cargadasAsync);
    }
}
