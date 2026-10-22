package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoral;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralCuadro;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralParidad;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] I6 PUERTA: <b>LA PARIDAD DEL BLOQUE</b> (GPU vs el espejo de la CPU, TODA la cadena).
 *
 * <p>QUE SE PRUEBA: que el cuadro que produce el coral en la GPU es el MISMO que produce la
 * referencia de CPU de cada pieza encadenada (corona -&gt; monda -&gt; riñon -&gt; componer -&gt;
 * reglas). Es el gate de correccion del fill: si el kernel y la referencia se separan, esto lo
 * dice bloque a bloque y con las coordenadas.
 *
 * <p>LA ESCENA: una llanura sintetica (superficie en y=71, por encima del nivel preliminar del
 * mundo en esa zona) =&gt; la piel tambien entra y las reglas se ejercitan.
 *
 * <p>EL CRITERIO: aqui se exige <b>0 bloques distintos</b>. El f32 puede mover una decision en el
 * BORDE de la superficie; si algun dia lo hace, el informe lo dice (cuantos y donde) y ese numero
 * es la firma que el General tiene que ver, no una tolerancia escondida (o_O).
 */
class ParidadTest {

    private static final int CELDAS_Y = 6;
    private static final int MIN_Y_CELL = 8;
    private static final int SUPERFICIE = 71;

    private static boolean gpuAvailable() {
        try {
            return OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    private record Mundo(RandomState estado, NoiseGeneratorSettings ajustes) {
    }

    private static Mundo mundo() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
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
        return new Mundo(RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), 1024L), settings);
    }

    @Test
    void laGpuYLaCpuDanElMismoBloque() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var mundo = mundo();
        var celda = new OrganelliumCoral.Cell(0, 0, MIN_Y_CELL, 4, 8, CELDAS_Y);
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        int by0 = MIN_Y_CELL * celda.cellH();

        // La medula sintetica (roca hasta la superficie, aire encima).
        float[] medula = new float[bx * by * bz];
        for (int z = 0; z < bz; z++) {
            for (int y = 0; y < by; y++) {
                for (int x = 0; x < bx; x++) {
                    medula[x + bx * (y + by * z)] = (by0 + y <= SUPERFICIE) ? 1.0f : -1.0f;
                }
            }
        }

        Object reglas = net.minecraft.data.worldgen.SurfaceRuleData.overworld();
        var paleta = OrganelliumCoralEscritura.paletaDeMundo(reglas);
        var ajustes = OrganelliumCoralCuadro.Ajustes.de(mundo.estado(), mundo.ajustes(), reglas,
                paleta, 0.0, 0, null);

        var gpu = OrganelliumCoralCuadro.ensamblar(celda, medula, null, ajustes);
        var informe = OrganelliumCoralParidad.verificar(celda, medula, null, ajustes, gpu);
        System.out.println("[ParidadTest] " + informe);

        assertTrue(informe.bloques() == bx * by * bz, "el informe tiene que cubrir la celda");
        assertEquals(0, informe.distintos(),
                "la GPU y la CPU no dan el mismo bloque: " + informe.detalle() + " (mu_μ)");

        // Y la escena es la que se cree: hierba en la superficie (no "todo piedra").
        assertEquals(Blocks.GRASS_BLOCK.defaultBlockState(),
                gpu.en(0, SUPERFICIE - by0, 0), "la superficie de la llanura es hierba");
    }
}
