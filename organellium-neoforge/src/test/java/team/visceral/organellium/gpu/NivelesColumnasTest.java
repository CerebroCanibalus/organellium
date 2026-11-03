// [DELTA] (2026-11-03) - Module: neoforge
//
// LA PUERTA DE LA MESA DE FALTANTES. Hasta hoy `nivelesDeColumnas` hacia el barrido FINO (49
// niveles por columna) mientras el tablero contestaba la MISMA pregunta con 13 + refino: dos
// respuestas al mismo numero segun por donde entrara la columna. Ahora hay una sola regla
// (`barridoColumnas`) y esta puerta exige que las dos den EXACTAMENTE lo mismo en columnas sueltas
// (no en una rejilla, que es lo que ya cubre `GruesoParidadTest`).
package team.visceral.organellium.gpu;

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

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

class NivelesColumnasTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** [DELTA] El build del DFCL es asincrono: sin calentarlo, el lote devuelve null. (x_x) */
    private static boolean calentar(net.minecraft.world.level.levelgen.NoiseRouter router) {
        var df = router.initialDensityWithoutJaggedness();
        int[] x = {0, 0};
        int[] y = {64, 68};
        int[] z = {0, 0};
        for (int i = 0; i < 400; i++) {
            if (team.visceral.organellium.worldgen.gpu.OrganelliumCoralRuidosGpu
                    .densidadDirecta(df, x, y, z) != null) {
                return true;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    @Test
    void gruesoYFinoDanElMismoNivelEnColumnasSueltas() {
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
        var params = OrganelliumCoralRinon.parametros(settings);
        Assumptions.assumeTrue(calentar(estado.router()), "el programa DFCL no compilo");

        // Las columnas de una celda y su anillo, alineadas a quart (como las faltantes reales).
        int[][] offsets = {{0, 0}, {-2, -1}, {-1, -1}, {0, -1}, {1, -1}, {-3, 0}, {-2, 0},
                {-1, 0}, {1, 0}, {-2, 1}, {-1, 1}, {0, 1}, {1, 1}};
        int n = 0;
        int[] qx = new int[offsets.length * 25];
        int[] qz = new int[offsets.length * 25];
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                for (int[] off : offsets) {
                    qx[n] = (cx + off[0]) * 16;
                    qz[n] = (cz + off[1]) * 16;
                    n++;
                }
            }
        }
        qx = java.util.Arrays.copyOf(qx, n);
        qz = java.util.Arrays.copyOf(qz, n);

        boolean gruesoAntes = OrganelliumCoralRinon.GRUESO;
        int[] fino;
        int[] grueso;
        try {
            OrganelliumCoralRinon.GRUESO = false;
            fino = OrganelliumCoralRinon.nivelesDeColumnas(estado.router(), params, qx, qz, n);
            OrganelliumCoralRinon.GRUESO = true;
            grueso = OrganelliumCoralRinon.nivelesDeColumnas(estado.router(), params, qx, qz, n);
        } finally {
            OrganelliumCoralRinon.GRUESO = gruesoAntes;
        }
        assertNotNull(fino, "el barrido FINO no corrio (lote nulo)");
        assertNotNull(grueso, "el barrido GRUESO no corrio (lote nulo)");

        int distintas = 0;
        int validas = 0;
        String primera = null;
        for (int m = 0; m < n; m++) {
            if (fino[m] != Integer.MAX_VALUE) {
                validas++;
            }
            if (fino[m] != grueso[m]) {
                distintas++;
                if (primera == null) {
                    primera = "(" + qx[m] + "," + qz[m] + "): fino=" + fino[m]
                            + " grueso=" + grueso[m];
                }
            }
        }
        assertTrue(validas > 0, "todas las columnas salieron sin superficie: la puerta no probo nada");
        assertTrue(distintas == 0, distintas + " columnas distintas de " + n + "; la primera "
                + primera);
        System.out.printf("[faltantes] %d columnas, %d con superficie, grueso == fino EXACTO%n",
                n, validas);
    }
}
