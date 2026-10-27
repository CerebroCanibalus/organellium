package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuRinon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] C2.3 PUERTA (el coral): <b>EL RIÑON</b> (el acuifero en la GPU).
 *
 * <p>QUE SE PRUEBA: que el kernel (la geometria de los 3 acuiferos mas cercanos + la presion, con
 * el {@code barrierNoise} INLINADO) decide lo mismo que la transcripcion de vanilla en Java sobre
 * las MISMAS tablas (los centros y los niveles, que arma la CPU con la aritmetica de vanilla).
 *
 * <p>LA REGION: no se elige "a ojo". El acuifero solo pone agua donde el ruido de inundacion
 * ({@code fluidLevelFloodedness}) lo dice =&gt; hay zonas de 32x32 bloques SIN acuifero (medido:
 * la primera region de la puerta tenia 0 bloques de agua y el test se habria pasado midiendo
 * nada). Por eso la puerta <b>busca</b> un origen con agua siguiendo un patron fijo (mismo seed,
 * mismo orden =&gt; determinista) y falla si no lo encuentra.
 *
 * <p>DOS CASOS, y por que los dos:
 * <ul>
 *   <li><b>barrera cero</b>: los dos lados calculan exactamente 0 =&gt; lo unico que puede
 *       diferenciarlos es la geometria o la transcripcion =&gt; tiene que coincidir CASI
 *       EXACTAMENTE (99,99%). Es la puerta de la LOGICA.</li>
 *   <li><b>barrera de verdad</b>: la GPU la evalua inlinada en f32 y la CPU en double =&gt; aqui
 *       se mide la FIRMA del coral (f32). Umbral 99,5%.</li>
 * </ul>
 */
class RinonTest {

    private static final int SEED = 1024;
    private static final int Y0 = 32;
    private static final int BY = 64;
    private static final int LADO = 32;

    /** La sustancia sintetica: roca por encima de la costa (64), fluido debajo. */
    private static float[] sustancia() {
        float[] f = new float[LADO * BY * LADO];
        for (int z = 0; z < LADO; z++) {
            for (int x = 0; x < LADO; x++) {
                for (int y = 0; y < BY; y++) {
                    f[x + LADO * (y + BY * z)] = (Y0 + y >= 64) ? 0.6f : -0.6f;
                }
            }
        }
        return f;
    }

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get()
                    .isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /** El mundo de la puerta: el estado (router + factoria) y los ajustes (mar, fluido, ruido). */
    private record Mundo(RandomState state, NoiseGeneratorSettings settings,
                         OrganelliumCoralRinon.Parametros params,
                         OrganelliumCoralRinon.Memoria mem) {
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
        RandomState state = RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), SEED);
        return new Mundo(state, settings, OrganelliumCoralRinon.parametros(settings),
                new OrganelliumCoralRinon.Memoria());
    }

    /**
     * [DELTA] Un origen con acuifero de verdad: recorre un patron fijo (determinista) y devuelve
     * el primero cuya region tiene agua. Si no hay ninguno, la puerta FALLA (no se salta: una
     * region seca mediria el vacio).
     */
    private static int[] origenConAgua(Mundo mundo) {
        float[] field = sustancia();
        int[][] candidatos = {
                {0, 0}, {64, 0}, {0, 64}, {64, 64}, {128, 0}, {0, 128},
                {128, 128}, {192, 64}, {64, 192}, {256, 256}, {-64, 64}, {64, -64}
        };
        for (int[] c : candidatos) {
            // [DELTA] (2026-10-23) UNA MEMORIA POR CANDIDATO: compartirla hacia que el numero
            // dependiera del ORDEN de la busqueda (el halo de un candidato precargaba parte del
            // siguiente) => el test podia elegir otro origen entre corridas. Es el mismo vicio que
            // el TABLERO de la celda elimina en produccion.
            var tablas = OrganelliumCoralRinon.tablas(c[0], Y0, c[1], LADO, BY, LADO,
                    mundo.state().router(), mundo.state().aquiferRandom(), mundo.params(),
                    new OrganelliumCoralRinon.Memoria());
            byte[] out = OrganelliumGpuRinon.calcularEnCpu(field, tablas, mundo.params().global(),
                    c[0], Y0, c[1], LADO, BY, LADO, null, 0.0);
            int agua = 0;
            for (byte b : out) {
                if (b == OrganelliumGpuRinon.AGUA) {
                    agua++;
                }
            }
            if (agua > 200) {
                return c;
            }
        }
        return null;
    }

    @Test
    void elRinonConBarreraCeroCoincideConVanilla() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        Mundo mundo = mundo();
        int[] origen = origenConAgua(mundo);
        assertTrue(origen != null,
                "ninguna de las 12 regiones de la puerta tiene acuifero: el test no tendria nada "
                        + "que medir (revisar la transcripcion del nivel de superficie) (o_O)");
        int x0 = origen[0];
        int z0 = origen[1];
        var tablas = OrganelliumCoralRinon.tablas(x0, Y0, z0, LADO, BY, LADO,
                mundo.state().router(), mundo.state().aquiferRandom(), mundo.params(),
                mundo.mem());
        float[] field = sustancia();
        var cero = OrganelliumCoralRinon.barreraCero();
        byte[] gpu = new byte[LADO * BY * LADO];
        OrganelliumGpuRinon.calcular(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get(),
                field, tablas, mundo.params().global(), x0, Y0, z0, LADO, BY, LADO, cero, 0.0f, gpu);

        byte[] cpu = OrganelliumGpuRinon.calcularEnCpu(field, tablas, mundo.params().global(),
                x0, Y0, z0, LADO, BY, LADO, null, 0.0);

        int iguales = 0;
        int agua = 0;
        int aire = 0;
        int lava = 0;
        for (int i = 0; i < gpu.length; i++) {
            if (gpu[i] == cpu[i]) {
                iguales++;
            }
            if (gpu[i] == OrganelliumGpuRinon.AGUA) {
                agua++;
            } else if (gpu[i] == OrganelliumGpuRinon.LAVA) {
                lava++;
            } else {
                aire++;
            }
        }
        assertTrue(agua > 200, "la region elegida no tiene agua (" + agua + ")");
        assertTrue(aire > 200, "la region no tiene aire (" + aire + ") => no hay borde que medir");
        assertEquals(0, lava, "el overworld con mar 63 no deberia tener lava en y>=32");

        double parecido = (double) iguales / gpu.length;
        System.out.println("[RinonTest] barrera CERO: origen=" + x0 + "," + z0 + " agua=" + agua
                + " aire=" + aire + " coincidencia=" + iguales + "/" + gpu.length);
        assertTrue(parecido >= 0.9999,
                "el riñon (GPU) no coincide con la transcripcion de vanilla: " + iguales + "/"
                        + gpu.length + " = " + parecido + " (minimo 0,9999) (mu_μ)");
    }

    @Test
    void elRinonConLaBarreraDeVerdadAguantaLaFirmaF32() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        Mundo mundo = mundo();
        int[] origen = origenConAgua(mundo);
        assertTrue(origen != null, "ninguna region de la puerta tiene acuifero (o_O)");
        int x0 = origen[0];
        int z0 = origen[1];
        var tablas = OrganelliumCoralRinon.tablas(x0, Y0, z0, LADO, BY, LADO,
                mundo.state().router(), mundo.state().aquiferRandom(), mundo.params(),
                mundo.mem());
        float[] field = sustancia();

        var barrera = OrganelliumCoralRinon.barrera(mundo.state().router());
        byte[] gpu = new byte[LADO * BY * LADO];
        OrganelliumGpuRinon.calcular(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get(),
                field, tablas, mundo.params().global(), x0, Y0, z0, LADO, BY, LADO, barrera, 0.0f, gpu);

        DensityFunction ruido = mundo.state().router().barrierNoise();
        byte[] cpu = OrganelliumGpuRinon.calcularEnCpu(field, tablas, mundo.params().global(),
                x0, Y0, z0, LADO, BY, LADO, ruido, 0.0);

        int iguales = 0;
        int agua = 0;
        int distintos = 0;
        for (int i = 0; i < gpu.length; i++) {
            if (gpu[i] == cpu[i]) {
                iguales++;
            } else {
                distintos++;
            }
            if (gpu[i] == OrganelliumGpuRinon.AGUA) {
                agua++;
            }
        }
        assertTrue(agua > 200, "sin agua la puerta de la barrera no mide nada (" + agua + ")");
        double parecido = (double) iguales / gpu.length;
        System.out.println("[RinonTest] barrera REAL: origen=" + x0 + "," + z0 + " agua=" + agua
                + " coincidencia=" + iguales + "/" + gpu.length + " distintos=" + distintos);
        assertTrue(parecido >= 0.995,
                "la barrera inlinada (f32) se aparta demasiado de vanilla: " + distintos
                        + " bloques de " + gpu.length + " (" + parecido + ", minimo 0,995) (￣ε￣＠)");
    }
}
