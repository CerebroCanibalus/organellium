// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralSuperficieGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * [DELTA] DIAGNOSTICO DEL KERNEL DE SUPERFICIES (2026-10-23): <b>el reloj decide la causa</b>.
 *
 * <p>EL FALLO: el kernel devuelve `-5 CL_OUT_OF_RESOURCES` y arrastra al dispositivo. Dos familias
 * de causa posibles, y son indistinguibles por el codigo de error:
 * <ul>
 *   <li><b>TDR de Windows</b>: el dispatch pasa de los 2 s del perro guardian y el SO reinicia la
 *       GPU. El fallo llega <b>despues de ~2000 ms</b>.</li>
 *   <li><b>Rechazo al lanzar</b>: el driver no puede dimensionar la pila/scratch por work-item de
 *       una funcion con ~2.000 llamadas anidadas. El fallo llega <b>en milisegundos</b>.</li>
 * </ul>
 *
 * <p>ESTE TEST barre tamanos crecientes (4, 9, 25, 100, 400, 1089 columnas) y para en el primero que
 * falle, imprimiendo tamano y milisegundos. La curva dice cual de las dos es: si el fallo aparece
 * siempre cerca de los 2 s, es tiempo (=> trocear el dispatch); si aparece a la primera con 4
 * columnas, es el kernel en si (=> subarboles).
 *
 * <p>ORDEN ASCENDENTE A PROPOSITO: si el dispositivo muere, los tamanos siguientes ya no sirven; asi
 * el corte se ve en UNA corrida.
 */
class SuperficieKernelDiagTest {

    private static final int Y0 = -64;
    private static final int BY = 384;

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private record Mundo(RandomState estado, NoiseGeneratorSettings ajustes) {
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
        return new Mundo(RandomState.create(settings, provider.lookupOrThrow(Registries.NOISE), 1024L),
                settings);
    }

    @Test
    void laCurvaDeTamanosDiceSiEsTiempoOLanzamiento() {
        org.junit.jupiter.api.Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(),
                "sin GPU no hay nada que diagnosticar");
        var mundo = mundo();
        var params = OrganelliumCoralRinon.parametros(mundo.ajustes());
        var router = mundo.estado().router();
        var densidad = OrganelliumCoralSuperficieGpu.funcion(router);
        int paso = Math.max(1, params.cellHeight());
        int yTop = params.minY() + params.altura();
        int nivelesY = (params.altura() / paso) + 1;

        // blocksX/blocksZ -> columnas del tablero (lado 4, halo 0): (lado/4 + 1)^2
        int[] lados = {4, 8, 16, 32, 64, 128};
        StringBuilder tabla = new StringBuilder("\n[tamanos] lados -> columnas : rep1 / rep2\n");
        for (int lado : lados) {
            // [DELTA] (2026-10-23) DOS REPETICIONES con tablero NUEVO cada una: la primera puede
            // pagar el calentamiento del driver (carga del binario, JIT); la segunda es el estado
            // estacionario. Sin separarlas, un coste fijo se confunde con un coste por columna.
            long[] msRep = new long[2];
            int cols = 0;
            for (int rep = 0; rep < 2; rep++) {
                var tablero = new OrganelliumCoralRinon.Tablero(0, 0, lado, lado, 0, 4, nivelesY,
                        yTop);
                cols = tablero.columnas();
                long t0 = System.nanoTime();
                int cargadas;
                try {
                    cargadas = OrganelliumCoralSuperficieGpu.barrido(OrganelliumGpuDevice.get(),
                            densidad, tablero, yTop, paso, (float) 0.390625);
                } catch (Throwable t) {
                    tabla.append(String.format("  %4d -> %5d columnas : EXCEPCION %s%n", lado,
                            cols, t));
                    System.out.println(tabla);
                    fail("el kernel fallo con un tablero de " + lado + "x" + lado + " (" + cols
                            + " columnas): " + t);
                    return;
                }
                msRep[rep] = (System.nanoTime() - t0) / 1_000_000L;
                if (cargadas != cols) {
                    tabla.append(String.format("  %4d -> %5d columnas : NO ESCRIBIO (%d)%n", lado,
                            cols, cargadas));
                    System.out.println(tabla);
                    fail("el kernel NO escribio todo con " + cols + " columnas (" + cargadas
                            + " cargadas): es el corte");
                    return;
                }
            }
            tabla.append(String.format("  %4d -> %5d columnas : %5d / %5d ms%n", lado, cols,
                    msRep[0], msRep[1]));
        }
        System.out.println(tabla);
    }
}
