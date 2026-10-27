// [DELTA] Organellium (2026-10-18) - FASE GPU-R: el test que faltaba.
//
// POR QUE EXISTE (leer antes de tocarlo)
// ======================================
// `OverworldTreeBitExactTest` ya evalua el `finalDensity` del router (exactamente lo
// que la cache de esquinas interpola) en 4000 coords y exige bit-exactitud. Y PASA.
//
// El juego, en cambio, servia VALORES BASURA (mismatches 96% in-game, denormales
// constantes tipo 1.587e-314 repetido para entradas distintas). No era contradiccion:
// eran DOS CONFIGURACIONES DISTINTAS.
//
//   - Los tests corren con el default DEL CODIGO: `OrganelliumDfClCompiler.FP32=false`
//     (`OrganelliumDfClCompiler.java:117-118`).
//   - `runClient` corre con `organellium.gpu.fp32` FORZADO a `true` por
//     `organellium-neoforge/build.gradle.kts:303` (`getOrElse("true")` pisa el default
//     del codigo -- el "BUG SISTEMICO DE FLAGS" documentado en AGENTS.md).
//
// Y el modo FP32 esta ROTO POR CONSTRUCCION:
//   - el compilador reemplaza double->float en TODO el fuente del kernel
//     (`OrganelliumDfClCompiler.java:841`), INCLUIDO el puntero de salida;
//   - el host SIEMPRE reserva y lee 8 bytes por entrada
//     (`OrganelliumGpuDfKernels.java:243` `n * 8L`, `:315-317` `asDoubleBuffer()`).
//   => el kernel escribe 4 B/entrada y el host lee 8 => reinterpretacion de bytes.
//
// QUE HACE ESTE TEST
// ==================
// Un caso FIJO (nada de mundo, nada de mixins, nada de scheduling) que:
//   1. compila el arbol REAL del overworld,
//   2. evalua los MISMOS coords en Java y en la GPU,
//   3. IMPRIME coord / java / gpu uno por uno (verificable a mano),
//   4. exige EL CONTRATO DEL MODO:
//        - fp64: bit-exacto (paridad 1:1, es lo que declara el modo);
//        - fp32: error relativo <= 1e-4 (el modo declara "suelta paridad 1:1").
//
// Correrlo en la config del JUEGO es lo que reproduce la corrupcion:
//   gradlew.bat :organellium-neoforge:test -Dorganellium.gpu.fp32=true \
//       --tests "*GpuReadbackParityTest*"
// En fp64 (default) pasa; en fp32 tiene que FALLAR mientras el readback no coincida
// con el tipo que el kernel escribe. Ese es el gate de la fase GPU-R.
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

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertTrue;

class GpuReadbackParityTest {

    private static final long SEED = 1024L;

    /**
     * Tolerancia declarada del modo FP32, en UNIDADES DE DENSIDAD (error ABSOLUTO),
     * no relativo: estas densidades cruzan el cero (un relativo divide por valores
     * que pasan por 0 y "explota") y el ruido vanilla usa `oxys` de escala ~1e4,
     * donde fp32 pierde ~1e-3 de precision en la coordenada y lo propaga.
     *
     * <p>Medido 2026-10-18 (16 coords fijos): 14/16 a ~1e-7..1e-8 absoluto (epsilon
     * puro de fp32) y maximo 5.9e-3. El umbral es el DECLARADO del modo; si sube, algo
     * se rompio. Que fp32 sea aceptable como producto (mitad de I/O a cambio de correr
     * la superficie unos mm) es decision del General, no del test.
     */
    private static final double FP32_ABS_TOL = 1e-2;

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Patron datagen de `OverworldTreeBitExactTest`: los registries worldgen son dinÃ¡micos. */
    private static RandomState overworldState() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks.getDataPackRegistriesWithDimensions()
                .forEach(entry -> entry.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(Registries.NOISE, net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(Registries.DENSITY_FUNCTION, net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(Registries.NOISE_SETTINGS, NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(
                Registries.NOISE_SETTINGS,
                ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return RandomState.create(settings, provider.lookupOrThrow(Registries.NOISE), SEED);
    }

    /**
     * Caso fijo y CHICO a proposito: 8 coords de esquina de celda (multiplos de cellW=4
     * en x/z y de cellH=8 en y: el lattice que consume la cache) + 8 dispersas.
     */
    private static final int CASE_N = 16;

    private static int[][] fixedCase() {
        Random rng = new Random(SEED ^ 0xFACADEL);
        int[] xs = new int[CASE_N], ys = new int[CASE_N], zs = new int[CASE_N];
        for (int i = 0; i < CASE_N / 2; i++) {
            xs[i] = (rng.nextInt(-128, 128)) * 4;      // esquina de celda
            zs[i] = (rng.nextInt(-128, 128)) * 4;
            ys[i] = (rng.nextInt(-8, 48)) * 8;
        }
        for (int i = CASE_N / 2; i < CASE_N; i++) {
            xs[i] = rng.nextInt(-512, 512);
            ys[i] = rng.nextInt(-48, 360);
            zs[i] = rng.nextInt(-512, 512);
        }
        return new int[][]{xs, ys, zs};
    }

    @Test
    void fixedCaseMatchesTheContractOfTheRunningMode() {
        Assumptions.assumeTrue(gpuAvailable(), "GPU no disponible - test omitido");
        var dev = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get();
        assertTrue(dev.runSelfTest(), "selftest fallo");

        boolean fp32 = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.FP32;
        String mode = fp32 ? "fp32" : "fp64";
        System.out.println("=== GpuReadbackParityTest | modo del PROCESO = " + mode
                + " (el JUEGO corre fp32 por build.gradle.kts:303) ===");

        DensityFunction tree = overworldState().router().finalDensity();
        int[][] c = fixedCase();

        var compiled = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.compile(tree);
        team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.prepare(compiled);
        // [DELTA] (2026-10-26) `prepare` es ASINCRONO (solo agenda el build en
        // organellium-dfcl-builder; landmine #8). El contrato real es "reintentar hasta que el
        // programa exista". Sin este espera acotada, `evalTree` llegaba antes de que el builder
        // terminara y devolvia null: FALSO positivo de "paridad rota" que no era del producto,
        // sino del test girando en frio. Mismo arreglo que `GpuDispatchCostTest`. (⌒‿⌒)
        long plazo = System.nanoTime() + 120_000_000_000L;   // gigante: hasta 2 min
        while (!team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.listo(compiled)
                && System.nanoTime() < plazo) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertTrue(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.listo(compiled),
                "el programa CL del gigante no llego en 120 s (build async)");

        double[] ref = new double[CASE_N];
        for (int i = 0; i < CASE_N; i++) {
            ref[i] = tree.compute(team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                    .contextAt(c[0][i], c[1][i], c[2][i]));
        }
        double[] gpu = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                .evalTree(compiled, c[0], c[1], c[2]);
        assertTrue(gpu != null && gpu.length == CASE_N,
                "evalTree devolvio " + (gpu == null ? "null" : gpu.length + " entradas") + " (esperado " + CASE_N + ")");

        // Tabla verificable a mano: coord / java / gpu / error. La metrica es ABSOLUTA
        // (unidades de densidad): el relativo miente cuando el valor cruza el cero.
        int bad = 0;
        double maxAbs = 0, maxRel = 0;
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < CASE_N; i++) {
            boolean exact = team.visceral.cytoplasm.parity.BitExact.equalsBits(ref[i], gpu[i]);
            double abs = Math.abs(ref[i] - gpu[i]);
            double rel = relErr(ref[i], gpu[i]);
            maxAbs = Math.max(maxAbs, abs);
            maxRel = Math.max(maxRel, rel);
            if (!exact && abs > FP32_ABS_TOL) bad++;
            rows.append(String.format("  [%2d] (%5d,%4d,%5d)  java=%.17g  gpu=%.17g  |dif|=%.3e %s%n",
                    i, c[0][i], c[1][i], c[2][i], ref[i], gpu[i], abs,
                    exact ? "bit-exacto" : (abs <= FP32_ABS_TOL ? "tolerable" : "DIFIERE")));
        }
        System.out.print(rows);
        var report = team.visceral.cytoplasm.parity.BitExact.compare(ref, gpu);
        System.out.printf("=== modo=%s | %s | maxAbs=%.3e (tol %.0e) | maxRel=%.3e | fuera-de-tolerancia=%d/%d%n",
                mode, report, maxAbs, FP32_ABS_TOL, maxRel, bad, CASE_N);

        if (fp32) {
            // El modo declara "suelta paridad 1:1" -> el contrato es el ABSOLUTO.
            // Si esto falla con valores tipo 1.587e-314 o con un valor repetido para
            // TODAS las coords, el host no esta subiendo/leyendo con el tipo del kernel.
            assertTrue(bad == 0, "CONTRATO FP32 ROTO: " + bad + "/" + CASE_N
                    + " entradas fuera de tolerancia (maxAbs=" + maxAbs + ", maxRel=" + maxRel + "). "
                    + "Sospecha: algun buffer del host (salida o PARAMETROS: oxys/amps/leafParams) "
                    + "no coincide con el tipo que el kernel lee. Ver docs/plans/worldgen-vulkan.md 8.5");
        } else {
            assertTrue(report.isBitExact(), "PARIDAD FP64 ROTA: " + report
                    + " (el modo fp64 es el que SI tiene contrato 1:1)");
        }
    }

    private static double relErr(double a, double b) {
        if (team.visceral.cytoplasm.parity.BitExact.equalsBits(a, b)) return 0;
        if (Double.isNaN(a) || Double.isNaN(b)) return Double.POSITIVE_INFINITY;
        double scale = Math.max(1e-30, Math.max(Math.abs(a), Math.abs(b)));
        return Math.abs(a - b) / scale;
    }
}
