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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] V2 - PUERTA DE PARIDAD DEL CAMINO POR BLOQUES: la GPU y el espejo de CPU dan EL MISMO
 * LECHO con el sesgo de oceano ENCENDIDO.
 *
 * <p>QUE SE PRUEBA: {@code OrganelliumCoralParidad.verificar} (GPU vs la referencia de CPU) sobre
 * una celda litoral con bioma oceanico en TODAS las columnas y profundidad 8. El desplazamiento
 * de alturas se aplica UNA vez en host en los DOS caminos (el mismo {@code int[]}) => la paridad
 * tiene que seguir SIENDO 0 bloques distintos: el sesgo no tiene derecho a abrir una via nueva.
 *
 * <p>LA ESCENA: celda 32x48x32 (2 chunks, minYCell=4 => fondo 32), medula solida hasta wy=40
 * (y=8 de la celda) y aire encima; nivel de agua 63 => columna sumergida. Superficie preliminar
 * CACHEADA a 40 en la Memoria (la cuenta no depende del ruido: rampa = (63-40)/24 &gt; 0.95, el
 * desplazamiento sale -8, el lecho cae al fondo de la celda con agua encima).
 *
 * <p>EL ANTI-FANTASMA (L30): el mismo cuadro con prof=0 cambia en el borde del lecho (y=8) de
 * solido a agua. Si la bandera no hace NADA, el test segundo lo dice con el numero.
 */
class OceanoParidadTest {

    private static final int MIN_Y_CELL = 4;
    private static final int CELDAS_Y = 6;
    private static final int CHUNCKS = 2;              // celda de 32x32 columnas
    private static final int FONDO = 40;               // el lecho de la medula (wy)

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
        paleta.id(Blocks.DEEPSLATE.defaultBlockState());

        // [DELTA] El bioma de MENTIRA: el valor es el bioma REAL del provider (el frio de las
        // reglas llama value()) y los tags los contesta el fake a PROPOSITO, sin depender de
        // los tags del bootstrap. El lambda devuelve la MISMA instancia: la TablaBiomas lo
        // cachea por ResourceKey. (o_O)
        final net.minecraft.core.Holder<Biome> real = mundo.provider()
                .lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.DEEP_OCEAN);
        final Holder<Biome> oc = new BiomaFalso(real.value(), Biomes.DEEP_OCEAN,
                Set.of(BiomeTags.IS_OCEAN));
        var ajustes = OrganelliumCoralCuadro.Ajustes.de(mundo.estado(), mundo.ajustes(),
                net.minecraft.data.worldgen.SurfaceRuleData.overworld(), paleta, 0.0, 0,
                (x, z, y) -> oc);

        // La superficie preliminar CACHEADA a mano: la cuenta del sesgo NO depende del ruido.
        for (int wz = -8; wz <= celda.startZ() + celda.blocksZ(); wz += 4) {
            for (int wx = -8; wx <= celda.startX() + celda.blocksX(); wx += 4) {
                ajustes.memoria().superficie(net.minecraft.core.BlockPos.asLong(wx, 0, wz),
                        FONDO);
            }
        }
        return new Preparado(ajustes, OrganelliumCoralCuadro.ensamblar(celda, medula, null,
                ajustes));
    }

    private static OrganelliumCoral.Cell celdaDe(int minY) {
        return new OrganelliumCoral.Cell(0, 0, MIN_Y_CELL, CHUNCKS, 8, CELDAS_Y);
    }

    private static OrganelliumCoral.Cell celdaDe() {
        return celdaDe(MIN_Y_CELL);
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
        System.clearProperty("organellium.oceanos.profundidad");
        System.clearProperty("organellium.oceanos.transicion");
    }

    @Test
    void laGpuYLaCpuDanElMismoLechoConElSesgoEncendido() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var mundo = mundo();
        var celda = celdaDe();
        var medula = medulaDe(celda);
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();

        System.setProperty("organellium.oceanos.profundidad", "8");
        System.setProperty("organellium.oceanos.transicion", "24");
        var preparado = preparar(celda, medula, mundo);
        assertNotNull(preparado.cuadro(), "el cuadro de la GPU tiene que salir");
        var informe = OrganelliumCoralParidad.verificar(celda, medula, null,
                preparado.ajustes(), preparado.cuadro());
        System.out.println("[OceanoParidadTest] " + informe);
        for (int[] p : informe.primeros()) {
            System.out.println("[OceanoParidadTest] diff (" + p[0] + "," + p[1] + "," + p[2]
                    + ") gpuId=" + p[3] + " cpuId=" + p[4]);
        }
        assertTrue(informe.bloques() == bx * by * bz, "el informe cubre la celda");
        assertEquals(0, informe.distintos(),
                "GPU y CPU divergen CON el sesgo: " + informe.detalle() + " (mu_mu)");

        // El lecho existe despues del desplazamiento (la corona no "desaparecio": el bug que
        // abrio esta puerta era agua hasta el fondo del mundo).
        assertNotEquals(Blocks.AIR.defaultBlockState(), preparado.cuadro().en(5, 0, 5),
                "y=0 es el lecho desplazado (wy=32): NO puede quedar aire");
    }

    @Test
    void elSesgoCambiaElTerrenoYLaParidadSeMantiene() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var mundo = mundo();
        var celda = celdaDe();
        var medula = medulaDe(celda);
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();

        // BRAZO A: sesgo APAGADO.
        System.clearProperty("organellium.oceanos.profundidad");
        System.clearProperty("organellium.oceanos.transicion");
        var sinSesgo = preparar(celda, medula, mundo);
        assertNotNull(sinSesgo.cuadro());

        // BRAZO B: sesgo ENCENDIDO (prof 8 => el lecho baja a wy=32 = el fondo de la celda).
        System.setProperty("organellium.oceanos.profundidad", "8");
        System.setProperty("organellium.oceanos.transicion", "24");
        var conSesgo = preparar(celda, medula, mundo);
        assertNotNull(conSesgo.cuadro());

        // Anti-fantasma: la bandera CAMINA el terreno (si no hay cambio, el sesgo no hizo nada).
        int distintos = 0;
        int primero = -1;
        for (int z = 0; z < bz; z++) {
            for (int y = 0; y < by; y++) {
                for (int x = 0; x < bx; x++) {
                    if (sinSesgo.cuadro().en(x, y, z) != conSesgo.cuadro().en(x, y, z)) {
                        distintos++;
                        if (primero < 0) {
                            primero = x | (y << 8) | (z << 16);
                        }
                    }
                }
            }
        }
        System.out.println("[OceanoParidadTest] sesgo cambia " + distintos + "/"
                + (bx * by * bz) + " bloques, primero idx=" + primero);
        assertTrue(distintos > 0, "L30: con la bandera encendida el terreno TIENE que cambiar");

        // Y el borde del lecho (y=8, wy=40) pasa de solido a agua/litio del rinon.
        System.out.println("[OceanoParidadTest] borde y=8: sin=" + sinSesgo.cuadro().en(5, 8, 5)
                + " con=" + conSesgo.cuadro().en(5, 8, 5));
        assertNotEquals(sinSesgo.cuadro().en(5, 8, 5), conSesgo.cuadro().en(5, 8, 5),
                "el borde del lecho tiene que moverse con el sesgo");
    }
}
