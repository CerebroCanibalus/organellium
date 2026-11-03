// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * [DELTA] (2026-10-26) PUERTA DE LA FASE 1b: grueso+refino da EXACTO lo mismo que el fino
 * en roca real (varias celdas, relieve variado, negativos y lejos). El grueso solo es
 * inexacto ante lente fina flotando entre dos muestras gruesas: si este test falla en
 * alguna celda, el flag GRUESO se apaga y la fase se retira (ver T1').
 */
class GruesoParidadTest {

    // Celdas en chunks (la (8,0) es la de la foto; el resto cubre relieve y signos).
    private static final int[][] CELDAS = {{8, 0}, {0, 0}, {-9, -7}, {30, -25}, {-40, 51}};

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /**
     * [DELTA] (2026-11-03) LA PUERTA ESTABA VACIA. Medido: imprimia `fino=0 grueso=0` en las CINCO
     * celdas y remataba con "TODAS las celdas exactas" — porque comparaba {@code MIN_VALUE} con
     * {@code MIN_VALUE}. Causa: el build del arbol DFCL es ASINCRONO, los 5 barridos corrian antes
     * de que terminara y `loteDensidad` devolvia null en todos. Ahora se calienta por el camino
     * real (`densidadDirecta`, la que usa `loteDensidad`) y se EXIGE que haya columnas de verdad.
     * (x_x)
     */
    private static void calentar(NoiseRouter router) {
        var df = router.initialDensityWithoutJaggedness();
        int[] x = {0, 0};
        int[] y = {64, 68};
        int[] z = {0, 0};
        for (int i = 0; i < 400; i++) {
            if (team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu
                    .densidadDirecta(df, x, y, z) != null) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Test
    void gruesoDaLoMismoQueFino() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay batch");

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
        calentar(estado.router());
        boolean gruesoAntes = OrganelliumCoralRinon.GRUESO;
        try {
            for (int[] cc : CELDAS) {
                int bx0 = cc[0] * 16;
                int bz0 = cc[1] * 16;
                var tabFino = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64,
                        32, 4, nivelesY, yTop);
                var tabGrueso = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64,
                        32, 4, nivelesY, yTop);

                OrganelliumCoralRinon.GRUESO = false;
                int fino = OrganelliumCoralRinon.precargarSuperficies(estado.router(), params,
                        tabFino);
                OrganelliumCoralRinon.GRUESO = true;
                int grueso = OrganelliumCoralRinon.precargarSuperficies(estado.router(), params,
                        tabGrueso);
                // [DELTA] (2026-11-03) Si no hay columnas, la comparacion de abajo es MIN_VALUE
                // contra MIN_VALUE y el test BENDICE el defecto (landmine 85). (x_x)
                assertEquals(tabFino.columnas(), fino,
                        "la precarga FINA no cargo ninguna columna en la celda (" + cc[0] + ","
                                + cc[1] + "): el lote de densidad no corrio");
                assertEquals(tabGrueso.columnas(), grueso,
                        "la precarga GRUESA no cargo ninguna columna en la celda (" + cc[0] + ","
                                + cc[1] + "): el lote de densidad no corrio");

                int nx = (64 + 64) / 4 + 1;
                int qx0 = QuartPos.toBlock(QuartPos.fromBlock(bx0 - 32));
                int qz0 = QuartPos.toBlock(QuartPos.fromBlock(bz0 - 32));
                int comparadas = 0;
                for (int cz = 0; cz < nx; cz++) {
                    for (int cx = 0; cx < nx; cx++) {
                        int qx = qx0 + cx * 4;
                        int qz = qz0 + cz * 4;
                        int a = tabFino.superficie(qx, qz);
                        int b = tabGrueso.superficie(qx, qz);
                        assertEquals(a, b, "grueso != fino en celda (" + cc[0] + "," + cc[1]
                                + ") columna (" + qx + "," + qz + ")");
                        comparadas++;
                    }
                }
                System.out.printf("[grueso] celda (%d,%d): fino=%d grueso=%d cols=%d EXACTO%n",
                        cc[0], cc[1], fino, grueso, comparadas);
            }
        } finally {
            OrganelliumCoralRinon.GRUESO = gruesoAntes;
        }
        System.out.println("[grueso] TODAS las celdas exactas");
    }
}
