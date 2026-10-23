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
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] PUERTA DEL BARRIDO DE SUPERFICIES EN GPU (2026-10-23): <b>el kernel da el MISMO nivel que
 * el barrido de CPU, columna a columna</b>.
 *
 * <p>POR QUE ES LA PUERTA QUE IMPORTA: el nivel de superficie del acuifero decide donde empieza el
 * agua y donde acaba (y con que nivel). Un desacuerdo de UN nivel mueve la superficie de una columna
 * entera. Y el kernel va en <b>f32</b> (la firma del coral) mientras la referencia va en <b>fp64</b>:
 * la comparacion es un umbral duro ({@code > 0.390625}), asi que aqui no vale "casi".
 *
 * <p>LO QUE MIDE: cuantas columnas discrepan y por cuanto. Si hay desacuerdos, se ven AQUI y no en un
 * mundo con el agua donde no toca.
 */
class SuperficieGpuTest {

    private static final int LADO = 64;      // una celda
    private static final int BY = 384;
    private static final int Y0 = -64;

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
    void elKernelDaElMismoNivelQueLaCpu() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(),
                "sin GPU no hay barrido en GPU");
        var mundo = mundo();
        var params = OrganelliumCoralRinon.parametros(mundo.ajustes());
        var router = mundo.estado().router();

        var tablero = new OrganelliumCoralRinon.Tablero(0, 0, LADO, LADO, 32, 4,
                (params.altura() / Math.max(1, params.cellHeight())) + 1,
                params.minY() + params.altura());
        // [DELTA] (2026-10-23) EL KERNEL, DIRECTAMENTE: si la puerta llamara a
        // `precargarSuperficies` probaria el camino por lotes cuando el flag esta apagado, y
        // pasaria sin haber ejercitado lo que dice probar. (o_O)
        int cargadas = team.visceral.organellium.worldgen.gpu.OrganelliumCoralSuperficieGpu.barrido(
                OrganelliumGpuDevice.get(),
                team.visceral.organellium.worldgen.gpu.OrganelliumCoralSuperficieGpu.funcion(router),
                tablero, params.minY() + params.altura(), Math.max(1, params.cellHeight()),
                (float) 0.390625);
        assertTrue(cargadas > 0, "el kernel no calculo ninguna columna (o_O)");
        assertEquals(tablero.columnas(), tablero.listas(),
                "el kernel tiene que dejar TODAS las columnas del tablero marcadas");

        // Referencia: el barrido de CPU con SU memoria (fp64), columna por columna.
        var mem = new OrganelliumCoralRinon.Memoria();
        int distintas = 0;
        int peor = 0;
        String primera = null;
        for (int i = 0; i < tablero.columnas(); i++) {
            int qx = tablero.qxDe(i);
            int qz = tablero.qzDe(i);
            int gpu = tablero.niveles()[i];
            int cpu = OrganelliumCoralRinon.superficie(qx, qz, router, params, mem);
            if (gpu != cpu) {
                distintas++;
                int d = Math.abs(gpu - cpu);
                if (d > peor) {
                    peor = d;
                }
                if (primera == null) {
                    primera = "(" + qx + "," + qz + "): gpu=" + gpu + " cpu=" + cpu;
                }
            }
        }
        String resumen = "columnas=" + tablero.columnas() + " distintas=" + distintas
                + " peor=" + peor + " primera=" + primera;
        System.out.println("[SuperficieGpuTest] " + resumen);
        assertEquals(0, distintas, "el kernel de superficies discrepa de la CPU: " + resumen);
    }
}
