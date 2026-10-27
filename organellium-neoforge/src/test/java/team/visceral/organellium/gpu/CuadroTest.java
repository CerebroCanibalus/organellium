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
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] I4 PUERTA: <b>EL CUADRO DE LA CELDA</b> (el encadenado completo del coral).
 *
 * <p>QUE SE PRUEBA: que las seis piezas, ENCADENADAS, producen un trozo de mundo coherente:
 * medula -&gt; corona -&gt; monda -&gt; riÃƒÂ±on -&gt; componer -&gt; reglas. Cada pieza tiene su
 * puerta; esta prueba el CABLEADO (el orden, los argumentos y la base sobre la que corren las
 * reglas).
 *
 * <p>LA ESCENA: una llanura sintetica con la superficie en y=71 (por ENCIMA del nivel de
 * superficie preliminar del mundo, que ahi es ~64: sin eso las reglas de superficie no se aplican
 * y el test mediria "todo es piedra", que es lo correcto pero no prueba nada).
 *
 * <p>LO QUE TIENE QUE SALIR: hierba en la superficie, tierra debajo (1 + la profundidad de la
 * superficie) y piedra mas abajo. Si el cableado estuviese mal (la corona de la monda en vez de
 * la del mundo, o las reglas sobre la base equivocada) sale piedra o sale tierra sin hierba (o_O).
 */
class CuadroTest {

    private static final int CELDA_CHUNKS = 4;
    private static final int CELL_H = 8;
    private static final int CELDAS_Y = 6;
    private static final int MIN_Y_CELL = 8;              // el Y de la celda: 64..111
    private static final int SUPERFICIE = 71;             // la superficie sintetica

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
        return new Mundo(RandomState.create(settings, provider.lookupOrThrow(Registries.NOISE), 1024L), settings);
    }

    @Test
    void elCuadroDeUnaLlanuraTieneHierbaTierraYPiedra() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var mundo = mundo();
        var celda = new OrganelliumCoral.Cell(0, 0, MIN_Y_CELL, 4, CELL_H, CELDAS_Y);
        int by0 = MIN_Y_CELL * CELL_H;
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();

        // LA MEDULA sintetica: +1 (roca) hasta la superficie, -1 (aire/fluido) por encima.
        float[] medula = new float[bx * by * bz];
        for (int z = 0; z < bz; z++) {
            for (int y = 0; y < by; y++) {
                for (int x = 0; x < bx; x++) {
                    int wy = by0 + y;
                    medula[x + bx * (y + by * z)] = (wy <= SUPERFICIE) ? 1.0f : -1.0f;
                }
            }
        }

        var paleta = new OrganelliumCoralEscritura.Paleta();
        paleta.id(Blocks.AIR.defaultBlockState());
        paleta.id(Blocks.STONE.defaultBlockState());
        paleta.id(Blocks.WATER.defaultBlockState());
        paleta.id(Blocks.LAVA.defaultBlockState());
        paleta.id(Blocks.GRASS_BLOCK.defaultBlockState());
        paleta.id(Blocks.DIRT.defaultBlockState());
        paleta.id(Blocks.GRAVEL.defaultBlockState());
        paleta.id(Blocks.SAND.defaultBlockState());
        paleta.id(Blocks.DEEPSLATE.defaultBlockState());

        var ajustes = OrganelliumCoralCuadro.Ajustes.de(mundo.estado(), mundo.ajustes(),
                net.minecraft.data.worldgen.SurfaceRuleData.overworld(), paleta, 0.0, 0, null);

        var cuadro = OrganelliumCoralCuadro.ensamblar(celda, medula, null, ajustes);
        assertNotNull(cuadro, "el cuadro tiene que salir");

        // La superficie de la celda (y=71 => local 7).
        int local = SUPERFICIE - by0;
        int hierba = 0;
        for (int z = 0; z < bz; z++) {
            for (int x = 0; x < bx; x++) {
                if (cuadro.en(x, local, z) == Blocks.GRASS_BLOCK.defaultBlockState()) {
                    hierba++;
                }
            }
        }
        assertEquals(bx * bz, hierba, "la superficie de la llanura tiene que ser hierba ("
                + hierba + "/" + (bx * bz) + "): el cableado de las reglas esta mal (o_O)");

        // Debajo: tierra (la piel), y mas abajo piedra.
        assertEquals(Blocks.DIRT.defaultBlockState(), cuadro.en(0, local - 1, 0),
                "el bloque justo debajo de la hierba es tierra");
        assertEquals(Blocks.STONE.defaultBlockState(), cuadro.en(0, 0, 0),
                "el fondo de la celda es piedra (la piel no llega)");
        assertEquals(Blocks.AIR.defaultBlockState(), cuadro.en(0, local + 1, 0),
                "por encima de la superficie es aire (la medula es negativa y no hay acuifero)");

        // La celda es la region: mide 64x64 bloques.
        assertEquals(64, bx, "la celda mide 4 chunks de ancho");
        assertTrue(cuadro.paleta().tamano() >= 5, "la paleta tiene los bloques de la piel");
    }
}
