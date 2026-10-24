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
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuRinon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) PUERTA DE LA FASE 2 (entera): las tablas ensambladas con hojas GPU
 * coinciden con el camino CPU en celdas reales. Centros EXACTOS (son enteros del RNG:
 * cualquier diferencia es bug de cableado, no precision). Niveles/tipos con conteo de
 * diffs: un flip de tipo es un lago visible y tumba la fase.
 */
class RejillaGpuTest {

    private static final int[][] CELDAS = {{0, 0}, {8, 0}, {-9, -7}};

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void tablasGpuDaLoMismoQueCpu() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay hojas");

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

        int cellH = Math.max(1, params.cellHeight());
        int nivelesY = (params.altura() / cellH) + 1;
        int yTop = params.minY() + params.altura();
        boolean rejillaAntes = OrganelliumCoralRinon.REJILLA_GPU;
        long hojasAntes = OrganelliumCoralRinon.N_HOJAS.get();
        try {
            for (int[] cc : CELDAS) {
                int bx0 = cc[0] * 16;
                int bz0 = cc[1] * 16;
                OrganelliumCoralRinon.REJILLA_GPU = false;
                var tabCpu = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64,
                        32, 4, nivelesY, yTop);
                OrganelliumCoralRinon.precargarSuperficies(estado.router(), params, tabCpu);
                var memCpu = new OrganelliumCoralRinon.Memoria();
                OrganelliumGpuRinon.Tablas tCpu = OrganelliumCoralRinon.tablas(
                        bx0, params.minY(), bz0, 64, params.altura(), 64, estado.router(),
                        estado.aquiferRandom(), params, memCpu, Integer.MAX_VALUE, tabCpu);

                OrganelliumCoralRinon.REJILLA_GPU = true;
                var tabGpu = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64,
                        32, 4, nivelesY, yTop);
                OrganelliumCoralRinon.precargarSuperficies(estado.router(), params, tabGpu);
                var memGpu = new OrganelliumCoralRinon.Memoria();
                OrganelliumGpuRinon.Tablas tGpu = OrganelliumCoralRinon.tablas(
                        bx0, params.minY(), bz0, 64, params.altura(), 64, estado.router(),
                        estado.aquiferRandom(), params, memGpu, Integer.MAX_VALUE, tabGpu);

                assertArrayEquals(tCpu.centros(), tGpu.centros(),
                        "centros distintos en celda (" + cc[0] + "," + cc[1] + "): cableado roto");
                int difNivel = 0;
                int maxDifNivel = 0;
                for (int k = 0; k < tCpu.niveles().length; k++) {
                    int d = Math.abs(tCpu.niveles()[k] - tGpu.niveles()[k]);
                    if (d > 0) {
                        difNivel++;
                        maxDifNivel = Math.max(maxDifNivel, d);
                    }
                }
                int difTipo = 0;
                for (int k = 0; k < tCpu.tipos().length; k++) {
                    if (tCpu.tipos()[k] != tGpu.tipos()[k]) {
                        difTipo++;
                    }
                }
                System.out.printf("[rejilla] celda (%d,%d): celdas=%d difNivel=%d (max %d)"
                                + " difTipo=%d%n",
                        cc[0], cc[1], tCpu.niveles().length, difNivel, maxDifNivel, difTipo);
                assertEquals(0, difTipo,
                        "el TIPO de fluido cambio en GPU: lago donde no toca");
                assertTrue(maxDifNivel <= 12,
                        "nivel fuera de un paso de grid: " + maxDifNivel);
            }
        } finally {
            OrganelliumCoralRinon.REJILLA_GPU = rejillaAntes;
        }
        // Sin esta linea el test seria vacuo (si loteHojas devolviera null, ambos caminos
        // serian CPU e "igualdad" no probaria nada).
        assertTrue(OrganelliumCoralRinon.N_HOJAS.get() > hojasAntes,
                "loteHojas nunca corrio: el test no probo el camino GPU");
        System.out.println("[rejilla] tablas GPU == CPU (centros exactos, tipos exactos)");
    }
}
