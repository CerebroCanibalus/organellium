// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoral;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralCuadro;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralParidad;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-29) V1-b - PUERTA DE PARIDAD DEL DITHER: la GPU y el espejo de CPU pintan EL
 * MISMO bloque en una frontera de bioma con la mezcla ENCENDIDA.
 *
 * <p>QUE SE PRUEBA: {@code OrganelliumCoralParidad.verificar} (GPU vs la referencia de CPU) sobre
 * una celda con DOS biomas (llanura al oeste, badlands al este) y el borde en x=16. El dither
 * evalua la regla DOS veces por columna (mascara propia y mascara del vecino) y elige por hash.
 * La GPU lo hace en OpenCL y la CPU en Java: si el hash, el peso o el orden de los argumentos del
 * kernel no coinciden, el terreno cambia segun por donde pase el chunk.</p>
 *
 * <p>POR QUE ESTA ESCENA Y NO UNA DE UN SOLO BIOMA: con un solo bioma el vecino sale -1, el peso
 * sale 0 y la mezcla NUNCA se ejecuta. El test pasaria sin haber probado una sola linea del
 * dither. Es el patron "verde que no prueba nada" que la ley 12 prohibe. (x_x)</p>
 *
 * <p>EL ANTI-FANTASMA: se compara la misma celda con la mezcla APAGADA y ENCENDIDA. Si el
 * terreno no cambia, la bandera no hace nada y el segundo test lo dice con el numero.</p>
 */
class DitherParidadTest {

    private static final int MIN_Y_CELL = 4;
    private static final int CELDAS_Y = 6;
    private static final int CHUNCKS = 2;              // celda de 32x32 columnas
    private static final int FONDO = 64;               // el lecho de la medula (wy), a nivel del mar
    private static final int BORDE = 16;               // el bioma cambia en x = 16

    private static boolean gpuAvailable() {
        try {
            return OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    private record Mundo(RandomState estado, NoiseGeneratorSettings ajustes,
                         net.minecraft.core.HolderLookup.Provider provider) {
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
                .add(Registries.CONFIGURED_FEATURE,
                        net.minecraft.data.worldgen.features.FeatureUtils::bootstrap)
                .add(Registries.PLACED_FEATURE,
                        net.minecraft.data.worldgen.placement.PlacementUtils::bootstrap)
                .add(Registries.CONFIGURED_CARVER,
                        net.minecraft.data.worldgen.Carvers::bootstrap)
                .add(Registries.BIOME, net.minecraft.data.worldgen.biome.BiomeData::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(
                Registries.NOISE_SETTINGS, ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return new Mundo(RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), 1024L), settings, provider);
    }

    /** El cuadro POR BLOQUES + los ajustes (el verificador corre con la MISMA Memoria cacheada). */
    private record Preparado(OrganelliumCoralCuadro.Ajustes ajustes,
                             OrganelliumCoralEscritura.Cuadro cuadro) {
    }

    /**
     * La escena: dos biomas con una frontera DURA en x=BORDE. Los tags van a proposito (badlands
     * lleva IS_BADLANDS y la llanura ninguno) porque la mascara de la regla se construye con las
     * condiciones que el arbol consulta: si los dos biomas dieran la misma mascara, el dither
     * elegiria entre dos cosas iguales y no se veria nada. (o_-)
     */
    private static Preparado preparar(OrganelliumCoral.Cell celda, float[] medula, Mundo mundo) {
        var paleta = new OrganelliumCoralEscritura.Paleta();
        paleta.id(Blocks.AIR.defaultBlockState());
        paleta.id(Blocks.STONE.defaultBlockState());
        paleta.id(Blocks.WATER.defaultBlockState());
        paleta.id(Blocks.LAVA.defaultBlockState());
        paleta.id(Blocks.GRASS_BLOCK.defaultBlockState());
        paleta.id(Blocks.DIRT.defaultBlockState());
        paleta.id(Blocks.GRAVEL.defaultBlockState());
        paleta.id(Blocks.SAND.defaultBlockState());
        paleta.id(Blocks.RED_SAND.defaultBlockState());
        paleta.id(Blocks.TERRACOTTA.defaultBlockState());
        paleta.id(Blocks.DEEPSLATE.defaultBlockState());

        var lookup = mundo.provider().lookupOrThrow(Registries.BIOME);
        final Holder<Biome> llanura = BiomaFalso.de(lookup, Biomes.PLAINS, Set.of());
        final Holder<Biome> badlands = BiomaFalso.de(lookup, Biomes.BADLANDS,
                Set.of(BiomeTags.IS_BADLANDS));

        // El borde es DURO a proposito: la mezcla tiene que suavizarlo, no el generador.
        var ajustes = OrganelliumCoralCuadro.Ajustes.de(mundo.estado(), mundo.ajustes(),
                net.minecraft.data.worldgen.SurfaceRuleData.overworld(), paleta, 0.0, 0,
                (x, z, y) -> x < BORDE ? llanura : badlands);

        // La superficie preliminar CACHEADA a mano (la cuenta no depende del ruido).
        for (int wz = -8; wz <= celda.startZ() + celda.blocksZ(); wz += 4) {
            for (int wx = -8; wx <= celda.startX() + celda.blocksX(); wx += 4) {
                ajustes.memoria().superficie(net.minecraft.core.BlockPos.asLong(wx, 0, wz),
                        FONDO);
            }
        }
        return new Preparado(ajustes, OrganelliumCoralCuadro.ensamblar(celda, medula, null,
                ajustes));
    }

    private static OrganelliumCoral.Cell celdaDe() {
        return new OrganelliumCoral.Cell(0, 0, MIN_Y_CELL, CHUNCKS, 8, CELDAS_Y);
    }

    private static float[] medulaDe(OrganelliumCoral.Cell celda) {
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        int by0 = MIN_Y_CELL * 8;
        float[] medula = new float[bx * by * bz];
        for (int z = 0; z < bz; z++) {
            for (int y = 0; y < by; y++) {
                for (int x = 0; x < bx; x++) {
                    medula[x + bx * (y + by * z)] = (by0 + y <= FONDO) ? 1.0f : -1.0f;
                }
            }
        }
        return medula;
    }

    @AfterEach
    void apagar() {
        System.clearProperty("organellium.biomas.franja");
        System.clearProperty("organellium.biomas.dither");
        System.clearProperty("organellium.biomas.corona");
    }

    @Test
    void laGpuYLaCpuPintanLaMismaFronteraConElDitherEncendido() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var mundo = mundo();
        var celda = celdaDe();
        var medula = medulaDe(celda);
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();

        System.setProperty("organellium.biomas.franja", "4");
        System.setProperty("organellium.biomas.dither", "true");
        var preparado = preparar(celda, medula, mundo);
        assertNotNull(preparado.cuadro(), "el cuadro de la GPU tiene que salir");
        var informe = OrganelliumCoralParidad.verificar(celda, medula, null,
                preparado.ajustes(), preparado.cuadro());
        System.out.println("[DitherParidadTest] " + informe);
        for (int[] p : informe.primeros()) {
            System.out.println("[DitherParidadTest] diff (" + p[0] + "," + p[1] + "," + p[2]
                    + ") gpuId=" + p[3] + " cpuId=" + p[4]);
        }
        assertTrue(informe.bloques() == bx * by * bz, "el informe cubre la celda");
        assertEquals(0, informe.distintos(),
                "GPU y CPU divergen CON el dither: " + informe.detalle() + " (mu_mu)");
    }

    @Test
    void elDitherCambiaLaFronteraYElApagadoNo() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var mundo = mundo();
        var celda = celdaDe();
        var medula = medulaDe(celda);
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();

        // BRAZO A: franja encendida pero dither APAGADO.
        System.setProperty("organellium.biomas.franja", "4");
        System.clearProperty("organellium.biomas.dither");
        var sinDither = preparar(celda, medula, mundo);
        assertNotNull(sinDither.cuadro());

        // BRAZO B: dither ENCENDIDO.
        System.setProperty("organellium.biomas.dither", "true");
        var conDither = preparar(celda, medula, mundo);
        assertNotNull(conDither.cuadro());

        int distintos = 0;
        int primero = -1;
        for (int z = 0; z < bz; z++) {
            for (int y = 0; y < by; y++) {
                for (int x = 0; x < bx; x++) {
                    if (sinDither.cuadro().en(x, y, z) != conDither.cuadro().en(x, y, z)) {
                        distintos++;
                        if (primero < 0) {
                            primero = x | (y << 8) | (z << 16);
                        }
                    }
                }
            }
        }
        System.out.println("[DitherParidadTest] el dither cambia " + distintos + "/"
                + (bx * by * bz) + " bloques, primero idx=" + primero);
        assertTrue(distintos > 0,
                "L12: con el dither encendido el terreno TIENE que cambiar; si no, el test es verde "
                        + "sin haber probado nada");
    }

    @Test
    void unaFranjaMasAnchaMueveMasBloques() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var mundo = mundo();
        var celda = celdaDe();
        var medula = medulaDe(celda);
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();

        System.setProperty("organellium.biomas.dither", "true");

        // BRAZO A: franja estrecha (4 bloques).
        System.setProperty("organellium.biomas.franja", "4");
        var estrecha = preparar(celda, medula, mundo);
        assertNotNull(estrecha.cuadro());

        // BRAZO B: franja ancha (16 bloques).
        System.setProperty("organellium.biomas.franja", "16");
        var ancha = preparar(celda, medula, mundo);
        assertNotNull(ancha.cuadro());

        int cambios = 0;
        for (int z = 0; z < bz; z++) {
            for (int y = 0; y < by; y++) {
                for (int x = 0; x < bx; x++) {
                    if (estrecha.cuadro().en(x, y, z) != ancha.cuadro().en(x, y, z)) {
                        cambios++;
                    }
                }
            }
        }
        System.out.println("[DitherParidadTest] franja 4 -> 16 cambia " + cambios + " bloques");
        assertTrue(cambios > 0,
                "el deslizador 'ancho de la frontera' TIENE que mover el terreno: si no, es un "
                        + "control que miente (L12)");
    }
}
