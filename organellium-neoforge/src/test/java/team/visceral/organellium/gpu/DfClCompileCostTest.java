package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Test;

import java.security.MessageDigest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) COSTE DE COMPILAR EL ARBOL + DETERMINISMO DEL FUENTE.
 *
 * <p>POR QUE EXISTE: el arbol overworld tarda <b>281 ms</b> en precargarse (A3) y de esos solo
 * <b>57 ms</b> son el build del driver: el resto es Java. Antes de optimizar habia que poder
 * MEDIRLO sin arrancar el juego, y habia que poder demostrar que la optimizacion <b>no cambia el
 * codigo emitido</b> (un cambio de fuente = terreno distinto, aunque compile).
 *
 * <p>MIDE: el tiempo de `compile(finalDensity)` del overworld real (misma semilla que
 * `EsqueletoGateTest`), con calentamiento. Imprime el SHA-256 del fuente para comparar contra el
 * volcado del juego (`-Dorganellium.dfcl.dump`) y contra el volcado de antes del cambio.
 *
 * <p>AFIRMA: (a) el fuente es <b>determinista</b> (dos compilaciones = mismo hash) y (b) no esta
 * vacio. No afirma tiempos: un umbral de ms en una maquina compartida es un test que falla por
 * el vecino, no por el codigo. (⌒‿⌒)
 *
 * <p>COMO SE MIDE EL ANTES/DESPUES: `-Dorganellium.dfcl.trace=true` reactiva la traza por nodo
 * (1.209 lineas/compilacion) y reproduce el estado anterior sin tocar codigo:
 * <pre>
 *   gradlew.bat :organellium-neoforge:test --tests "*DfClCompileCostTest*" --rerun-tasks
 *   gradlew.bat :organellium-neoforge:test --tests "*DfClCompileCostTest*" --rerun-tasks -Dorganellium.dfcl.trace=true
 * </pre>
 */
class DfClCompileCostTest {

    private static final long SEED = 1024L;
    private static final int REPS = 3;

    private static RandomState overworldState() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks
                .getDataPackRegistriesWithDimensions()
                .forEach(e -> e.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(Registries.NOISE, net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(Registries.DENSITY_FUNCTION,
                        net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(Registries.NOISE_SETTINGS,
                        net.minecraft.world.level.levelgen.NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(Registries.NOISE_SETTINGS,
                ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), SEED);
    }

    private static String sha256(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    @Test
    void costeYDeterminismo() throws Exception {
        var state = overworldState();
        var root = state.router().finalDensity();

        // Calentamiento: JIT + primera pasada de reflexion (packPerlin lee los campos).
        var caliente = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.compile(root);
        String ref = sha256(caliente.kernelSource);

        long[] ms = new long[REPS];
        String[] hashes = new String[REPS];
        for (int i = 0; i < REPS; i++) {
            long t0 = System.nanoTime();
            var c = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.compile(root);
            ms[i] = (System.nanoTime() - t0) / 1_000_000L;
            hashes[i] = sha256(c.kernelSource);
        }

        System.out.println("[DfClCoste] fuente=" + caliente.kernelSource.length() + " chars"
                + " funcs=" + caliente.leafOrder.size() + " hojas"
                + " sha256=" + ref.substring(0, 16) + "..");
        System.out.println("[DfClCoste] trace=" + System.getProperty("organellium.dfcl.trace", "false")
                + " fp32=" + System.getProperty("organellium.gpu.fp32", "false")
                + " reps(ms)=" + java.util.Arrays.toString(ms));
        System.out.println("[DfClCoste] mediana=" + java.util.Arrays.stream(ms).sorted()
                .skip(REPS / 2).findFirst().orElse(-1) + " ms");

        assertTrue(caliente.kernelSource.length() > 100_000,
                "el arbol overworld tiene que ser grande (era 214k chars)");
        for (int i = 0; i < REPS; i++) {
            assertEquals(ref, hashes[i], "el fuente del arbol NO es determinista (rep " + i + ")");
        }
    }
}
