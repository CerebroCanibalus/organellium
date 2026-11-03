// [DELTA] (2026-11-03) - Module: neoforge
//
// LA PUERTA DEL CAMPO DE LAS 5 HOJAS. La rejilla de una celda de 64x64 abarca 6x6xgsY celdas de
// rejilla para un span de 4: cada centro lo piden hasta 4 celdas vecinas y las 5 hojas son
// funciones puras de la posicion. El campo las cachea; esta puerta exige (1) mismos VALORES que sin
// campo, (2) que la segunda pasada NO dispare ni un lote, y (3) que el campo este acotado.
package team.visceral.organellium.gpu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

import team.visceral.organellium.worldgen.gpu.OrganelliumCampoHojas;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

class CampoHojasTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** [DELTA] El campo NO puede crecer sin freno (la version sin tope se comia el pregen). (o_-) */
    @Test
    void elCampoEstaAcotadoYDesalojaPorGeneracion() {
        OrganelliumCampoHojas campo = new OrganelliumCampoHojas(1024);
        for (int i = 0; i < 5000; i++) {
            campo.guardar(i, 0, 0, new double[]{i, i + 1, i + 2, i + 3, i + 4});
        }
        assertTrue(campo.columnas() <= 1024, "se paso del tope: " + campo.columnas());
        assertTrue(campo.desalojos() >= 1, "no desalojo ni una vez en 5000 inserciones");
        int quedan = 0;
        for (int i = 0; i < 5000; i++) {
            double[] v = campo.celda(i, 0, 0);
            if (v != null) {
                assertEquals(i, (int) v[0], "valor corrupto en la celda " + i);
                quedan++;
            }
        }
        assertEquals(campo.columnas(), quedan, "el censo y la lectura no coinciden");
    }

    @Test
    void laRejillaVecinaHeredaYDaLoMismo() {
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

        var mem = new OrganelliumCoralRinon.Memoria();
        boolean antes = OrganelliumCoralRinon.CAMPO_HOJAS;
        OrganelliumCoralRinon.Hojas sin;
        OrganelliumCoralRinon.Hojas con1;
        OrganelliumCoralRinon.Hojas con2;
        long h0;
        long h1;
        long h2;
        try {
            OrganelliumCoralRinon.CAMPO_HOJAS = false;
            sin = OrganelliumCoralRinon.loteHojasTodo(0, 0, 0, 6, 6, 6,
                    estado.router(), estado.aquiferRandom(), mem);
            OrganelliumCoralRinon.CAMPO_HOJAS = true;
            h0 = OrganelliumCoralRinon.N_HOJAS.get();
            con1 = OrganelliumCoralRinon.loteHojasTodo(0, 0, 0, 6, 6, 6,
                    estado.router(), estado.aquiferRandom(), mem);
            h1 = OrganelliumCoralRinon.N_HOJAS.get();
            con2 = OrganelliumCoralRinon.loteHojasTodo(0, 0, 0, 6, 6, 6,
                    estado.router(), estado.aquiferRandom(), mem);
            h2 = OrganelliumCoralRinon.N_HOJAS.get();
        } finally {
            OrganelliumCoralRinon.CAMPO_HOJAS = antes;
        }
        assertNotNull(sin, "la rejilla sin campo no corrio");
        assertNotNull(con1, "la rejilla con campo no corrio");
        assertNotNull(con2, "la segunda pasada con campo no corrio");

        assertArrayEquals(sin.erosion, con1.erosion, 0.0, "erosion");
        assertArrayEquals(sin.depth, con1.depth, 0.0, "depth");
        assertArrayEquals(sin.flood, con1.flood, 0.0, "flood");
        assertArrayEquals(sin.spread, con1.spread, 0.0, "spread");
        assertArrayEquals(sin.lava, con1.lava, 0.0, "lava");
        assertArrayEquals(con1.erosion, con2.erosion, 0.0, "erosion (2a pasada)");

        assertEquals(1L, h1 - h0, "la PRIMERA pasada tiene que evaluar un lote");
        assertEquals(0L, h2 - h1, "la SEGUNDA pasada no puede evaluar NADA (todo heredado)");
        assertEquals(216, mem.hojas().columnas(), "el campo no guardo las 216 celdas de la rejilla");
        System.out.printf("[hojas] 6x6x6 celdas: 1 lote, despues 0; campo=%d%n",
                mem.hojas().columnas());
    }
}
