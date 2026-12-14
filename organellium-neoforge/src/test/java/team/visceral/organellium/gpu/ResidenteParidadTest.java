// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.PalettedContainer;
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
 * [DELTA] PUERTA DEL CAMINO RESIDENTE (2026-10-23): <b>la celda entera en la GPU da LOS MISMOS
 * BLOQUES que el camino por bloque</b>.
 *
 * <p>POR QUE ES LA PUERTA QUE IMPORTA: se cambio la cadena entera (el campo deja de ir y venir por
 * PCIe, la base y los topes pasan a kernels, y la escritura pasa a ser "la GPU empaqueta / la CPU
 * asigna"). Un error ahi no da ningun stack trace: da terreno incorrecto. Asi que la MISMA celda
 * (misma medula, mismo mundo) se produce por los dos caminos y se comparan los <b>196.608
 * bloques</b> uno a uno, a traves de la seccion ya INSTALADA (lo que el juego va a ver).
 */
class ResidenteParidadTest {

    private static final int CELDA_CHUNKS = 4;
    private static final int CELL_H = 8;
    private static final int CELDAS_Y = 6;
    private static final int MIN_Y_CELL = 8;              // la celda: y 64..111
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
        return new Mundo(RandomState.create(settings, provider.lookupOrThrow(Registries.NOISE), 1024L),
                settings);
    }

    /**
     * [DELTA] EL BUG DEL ALIASING (2026-10-23): dos celdas seguidas en el MISMO hilo NO pueden
     * compartir los arrays de la seccion empaquetada.
     *
     * <p>POR QUE: con el pipeline residente, la GPU escribe en buffers REUSADOS (uno por hilo) y el
     * {@code Empaquetado} se guarda en la cache de cuadros mientras sus 16 chunks se sirven. Si el
     * `Empaquetado` apuntase a esos buffers, la celda siguiente los pisaria y los chunks de la
     * anterior instalarian <b>los bloques de otra celda</b> — sin ningun error, solo terreno
     * cambiado. Medido en live: 282 celdas producidas para ~2.500 chunks servidos desde la cache.
     */
    @Test
    void producirDosCeldasSeguidasNoPisaLaPrimera() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");
        var mundo = mundo();
        var celda = new OrganelliumCoral.Cell(0, 0, MIN_Y_CELL, CELDA_CHUNKS, CELL_H, CELDAS_Y);
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();
        var paleta = new OrganelliumCoralEscritura.Paleta();
        paleta.id(Blocks.AIR.defaultBlockState());
        paleta.id(Blocks.STONE.defaultBlockState());
        paleta.id(Blocks.WATER.defaultBlockState());
        paleta.id(Blocks.LAVA.defaultBlockState());
        paleta.id(Blocks.DIRT.defaultBlockState());
        var ajustes = OrganelliumCoralCuadro.Ajustes.de(mundo.estado(), mundo.ajustes(),
                net.minecraft.data.worldgen.SurfaceRuleData.overworld(), paleta, 0.0, 0, null);

        float[] todoRoca = new float[bx * by * bz];
        java.util.Arrays.fill(todoRoca, 1.0f);
        float[] todoAire = new float[bx * by * bz];
        java.util.Arrays.fill(todoAire, -1.0f);

        var a = OrganelliumCoralCuadro.ensamblarResidentePruebas(celda, todoRoca, ajustes);
        assertNotNull(a);
        var ea = a.secciones();
        int sec = ea.seccion(0, 0, 0);
        int uniA = ea.uniforme()[sec];
        long selloA = ea.longsDeSeccion(sec)[(sec % ea.secY()) * ea.longsPorSeccion()];
        assertEquals(paleta.id(Blocks.STONE.defaultBlockState()), uniA,
                "la celda de roca tiene que dar una seccion de abajo UNIFORME de piedra");

        var b = OrganelliumCoralCuadro.ensamblarResidentePruebas(celda, todoAire, ajustes);
        assertNotNull(b);
        int uniB = b.secciones().uniforme()[sec];
        assertEquals(paleta.id(Blocks.AIR.defaultBlockState()), uniB,
                "la celda de aire tiene que dar una seccion UNIFORME de aire");

        assertEquals(uniA, ea.uniforme()[sec], "ALIASING: la celda A se piso al producir la B "
                + "(sus chunks instalarian los bloques de otra celda)");
        assertEquals(selloA, ea.longsDeSeccion(sec)[(sec % ea.secY()) * ea.longsPorSeccion()],
                "ALIASING: los longs de la celda A se pisaron");
        assertTrue(uniA != uniB, "las dos celdas dan lo mismo: el test no probaria nada");
    }

    @Test
    void laCeldaResidenteDaLosMismosBloquesQueElCaminoPorBloque() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var mundo = mundo();
        var celda = new OrganelliumCoral.Cell(0, 0, MIN_Y_CELL, CELDA_CHUNKS, CELL_H, CELDAS_Y);
        int by0 = MIN_Y_CELL * CELL_H;
        int bx = celda.blocksX();
        int by = celda.blocksY();
        int bz = celda.blocksZ();

        // La medula sintetica: roca hasta la superficie, aire encima. Y una "cueva" en un rincon
        // para que la monda tenga que decidir de verdad (no solo la banda de la corona).
        float[] medula = new float[bx * by * bz];
        for (int z = 0; z < bz; z++) {
            for (int y = 0; y < by; y++) {
                for (int x = 0; x < bx; x++) {
                    int wy = by0 + y;
                    boolean cueva = x >= 8 && x < 20 && z >= 8 && z < 20 && wy >= 66 && wy < 70;
                    medula[x + bx * (y + by * z)] = (wy <= SUPERFICIE && !cueva) ? 1.0f : -1.0f;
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

        // CAMINO VIEJO: ids por bloque en la CPU.
        var bloques = OrganelliumCoralCuadro.ensamblar(celda, medula, null, ajustes);
        assertNotNull(bloques, "el cuadro por bloque tiene que salir");
        // CAMINO NUEVO: todo en la GPU, con la seccion ya instalada.
        var residente = OrganelliumCoralCuadro.ensamblarResidentePruebas(celda, medula, ajustes);
        assertNotNull(residente, "el cuadro residente tiene que salir");
        assertNotNull(residente.secciones(), "el camino residente tiene que venir EMPAQUETADO");

        var e = residente.secciones();
        int secX = bx / 16;
        int secZ = bz / 16;
        int secY = by / 16;
        int distintos = 0;
        int total = 0;
        String primero = null;
        for (int cz = 0; cz < secZ; cz++) {
            for (int cx = 0; cx < secX; cx++) {
                for (int sy = 0; sy < secY; sy++) {
                    var contenedor = new PalettedContainer<>(
                            net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,
                            Blocks.AIR.defaultBlockState(),
                            PalettedContainer.Strategy.SECTION_STATES);
                    OrganelliumCoralEscritura.instalarEn(contenedor, paleta.estados(), e,
                            e.seccion(cx, cz, sy));
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                var esperado = bloques.en(cx * 16 + x, sy * 16 + y, cz * 16 + z);
                                var real = contenedor.get(x, y, z);
                                total++;
                                if (esperado != real) {
                                    distintos++;
                                    if (primero == null) {
                                        primero = "(" + (cx * 16 + x) + "," + (sy * 16 + y) + ","
                                                + (cz * 16 + z) + "): bloque=" + esperado
                                                + " residente=" + real;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        assertTrue(total > 0, "no se comparo nada");
        assertEquals(0, distintos, distintos + "/" + total + " bloques distintos entre el camino "
                + "por bloque y el residente. El primero: " + primero);
    }
}
