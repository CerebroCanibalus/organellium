// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.QuartPos;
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
import org.lwjgl.BufferUtils;
import org.lwjgl.opencl.CL10;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuRinon;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) PUERTA DE LA FUSION (B1): la rejilla del acuifero ensamblada EN EL
 * DEVICE da EXACTAMENTE lo mismo que el bucle CPU (`estadoDeHojas`), celda a celda.
 *
 * <p>Si esto falla, el flag `organellium.coral.ensamble.gpu` no puede encenderse: el terreno
 * cambiaria (el acuifero decide donde hay agua/lava). Centros, niveles y tipos son enteros y
 * bytes: la igualdad es EXACTA, no una tolerancia.
 */
class EnsambleGpuTest {

    private static final int[][] CELDAS = {{8, 0}, {0, 0}, {-9, -7}};

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void rejillaDelDeviceIgualALaCpu() throws Exception {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay device");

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
        boolean antes = OrganelliumCoralRinon.ENSAMBLE_RINON;
        long extrasAntes = OrganelliumCoralRinon.N_EXTRA.get();
        try {
            for (int[] cc : CELDAS) {
                int bx0 = cc[0] * 16;
                int bz0 = cc[1] * 16;
                var tab = new OrganelliumCoralRinon.Tablero(bx0, bz0, 64, 64,
                        OrganelliumCoralRinon.HALO, 4,
                        nivelesY, yTop);
                OrganelliumCoralRinon.precargarSuperficies(estado.router(), params, tab);
                int tope = Integer.MAX_VALUE;

                // CPU (el camino de siempre).
                OrganelliumCoralRinon.ENSAMBLE_RINON = false;
                OrganelliumGpuRinon.Tablas cpu = OrganelliumCoralRinon.tablas(
                        bx0, params.minY(), bz0, 64, params.altura(), 64, estado.router(),
                        estado.aquiferRandom(), params, new OrganelliumCoralRinon.Memoria(),
                        tope, tab);

                // Device (la fusion).
                // [DELTA] (2026-10-26) REINTENTO CON DEADLINE. `rejillaEnDispositivo` devuelve
                // null si las 5 hojas de ruido no tienen programa listo, y los programas se
                // construyen ASINCRONOS (`organellium-dfcl-builder`). El test llamaba UNA vez y
                // pasaba por suerte: al acelerar el compilador (315 -> 20 ms) llega antes y el
                // build ya no ha terminado => null. Mismo patron que `EsqueletoGateTest`.
                OrganelliumCoralRinon.ENSAMBLE_RINON = true;
                OrganelliumCoralRinon.RejillaDev dev = null;
                long plazo = System.nanoTime()
                        + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
                while (System.nanoTime() < plazo) {
                    dev = OrganelliumCoralRinon.rejillaEnDispositivo(OrganelliumGpuDevice.get(),
                            estado.router(), estado.aquiferRandom(), params,
                            new OrganelliumCoralRinon.Memoria(), tab,
                            bx0, params.minY(), bz0, 64, params.altura(), 64, tope);
                    if (dev != null) {
                        break;
                    }
                    Thread.sleep(25);
                }
                assertNotNull(dev, "el device devolvio null en celda (" + cc[0] + "," + cc[1]
                        + ") tras 60 s: el test no probo el camino nuevo");
                int[] centrosDev;
                int[] nivelesDev;
                byte[] tiposDev;
                try {
                    centrosDev = leerInts(dev.bufCentros, cpu.centros().length);
                    nivelesDev = leerInts(dev.bufNiveles, cpu.niveles().length);
                    tiposDev = leerBytes(dev.bufTipos, cpu.tipos().length);
                } finally {
                    CL10.clReleaseMemObject(dev.bufNiveles);
                    CL10.clReleaseMemObject(dev.bufTipos);
                    CL10.clReleaseMemObject(dev.bufCentros);
                }

                assertArrayEquals(cpu.centros(), centrosDev,
                        "centros distintos en celda (" + cc[0] + "," + cc[1] + ")");
                assertArrayEquals(cpu.niveles(), nivelesDev,
                        "niveles distintos en celda (" + cc[0] + "," + cc[1] + ")");
                assertArrayEquals(cpu.tipos(), tiposDev,
                        "tipos de fluido distintos (lago donde no toca) en celda ("
                                + cc[0] + "," + cc[1] + ")");
                System.out.printf("[ensamble] celda (%d,%d): %d celdas EXACTAS%n",
                        cc[0], cc[1], cpu.niveles().length);
            }
        } finally {
            OrganelliumCoralRinon.ENSAMBLE_RINON = antes;
        }
        // La mesa de faltantes TIENE que haberse usado: es el mecanismo que permite dejar el
        // tablero en halo 32 (sin ella, esas columnas no existirian y el device las inventaria).
        long extras = OrganelliumCoralRinon.N_EXTRA.get() - extrasAntes;
        assertTrue(extras > 0, "la mesa de faltantes no se uso: el test no probo el mecanismo");
        System.out.printf("[ensamble] columnas de la mesa de faltantes: %d%n", extras);
        System.out.println("[ensamble] rejilla del device == CPU (centros exactos, tipos exactos)");
    }

    private static int[] leerInts(long buf, int n) {
        IntBuffer out = BufferUtils.createIntBuffer(n);
        int err = CL10.clEnqueueReadBuffer(OrganelliumGpuDevice.get().queue(), buf, true, 0L,
                out, null, null);
        assertTrue(err == CL10.CL_SUCCESS, "read ints err=" + err);
        int[] r = new int[n];
        out.get(r);
        return r;
    }

    private static byte[] leerBytes(long buf, int n) {
        ByteBuffer out = BufferUtils.createByteBuffer(n);
        int err = CL10.clEnqueueReadBuffer(OrganelliumGpuDevice.get().queue(), buf, true, 0L,
                out, null, null);
        assertTrue(err == CL10.CL_SUCCESS, "read bytes err=" + err);
        byte[] r = new byte[n];
        out.get(r);
        return r;
    }
}
