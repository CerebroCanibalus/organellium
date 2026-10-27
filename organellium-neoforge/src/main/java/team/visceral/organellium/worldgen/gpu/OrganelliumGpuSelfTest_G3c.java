// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.Random;

/**
 * [DELTA] W-GPU G3c-0: compilacion y validacion del ARBOL OVERWORLD REAL.
 *
 * <p>Toma el RandomState vanilla del servidor, compila finalDensity a OpenCL
 * y valida bit-exacto vs Java compute() en posiciones reales de mundo.
 * Los Markers delegan directo en ambos lados (contexto no-NoiseChunk),
 * asi que la comparacion es de la funcion pura completa.
 */
public final class OrganelliumGpuSelfTest_G3c {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    private static final int SAMPLES = 50_000;

    /**
     * [DELTA] (2026-10-21) EL INSTRUMENTO SE APAGA POR DEFECTO. Este auto-test compila el arbol
     * REAL (456 K chars) y `prepare`a su programa =&gt; en una corrida de rendimiento compite con
     * el fill por la GPU y lo deja sin turno (medido: los lattice del arbol real a 5-13 s por
     * region y el coral sin esqueleto). Regla del proyecto: los instrumentos NUNCA son default.
     * Encender: {@code -Dorganellium.gpu.g3c=true}.
     */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.gpu.g3c");

    private static volatile boolean done = false;

    private OrganelliumGpuSelfTest_G3c() {
    }

    public static void runOnce(MinecraftServer server) {
        if (!ENABLED) {
            LOGGER.info("[W-GPU G3c] apagado (instrumento): -Dorganellium.gpu.g3c=true lo enciende");
            return;
        }
        if (done) return;
        synchronized (OrganelliumGpuSelfTest_G3c.class) {
            if (done) return;
            done = true;
        }
        try {
            var dev = OrganelliumGpuDevice.get();
            if (!dev.isAvailable()) {
                LOGGER.info("[W-GPU G3c] GPU inactiva - self-test omitido");
                return;
            }

            ServerLevel overworld = server.overworld();
            long seed = overworld.getSeed();
            ResourceKey<NoiseGeneratorSettings> settingsKey = ResourceKey.create(
                    Registries.NOISE_SETTINGS,
                    net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld"));

            // Settings para minY/height (del registro vanilla).
            NoiseGeneratorSettings settings = overworld.registryAccess()
                    .lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(settingsKey).value();

            RandomState randomState = RandomState.create(
                    settings,
                    overworld.registryAccess().lookupOrThrow(Registries.NOISE),
                    seed);

            DensityFunction finalDensity = randomState.router().finalDensity();

            // NOTA: conteo via mapAll descartado — el arbol es tan profundo que el
            // visitante recursivo da StackOverflow (los wrappers clonan identidad).

            LOGGER.info("[W-GPU G3c] compilando finalDensity overworld real...");
            long t0 = System.nanoTime();
            var compiled = OrganelliumDfClCompiler.compile(finalDepthSafe(finalDensity));
            long compileMs = (System.nanoTime() - t0) / 1_000_000;
            LOGGER.info("[W-GPU G3c] compilado en {} ms ({} chars)", compileMs,
                    compiled.kernelSource.length());
            try {
                java.nio.file.Files.writeString(
                        java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "dfcl-overworld.cl"),
                        compiled.kernelSource);
                LOGGER.info("[W-GPU G3c] kernel dump escrito a tmp");
            } catch (Exception e) {
                LOGGER.warn("[W-GPU G3c] dump fallo: {}", e.toString());
            }

            // Posiciones worldgen realistas.
            int minY = settings.noiseSettings().minY();
            int height = settings.noiseSettings().height();
            Random rng = new Random(seed ^ 0xC0DE);
            int[] xs = new int[SAMPLES];
            int[] ys = new int[SAMPLES];
            int[] zs = new int[SAMPLES];
            for (int i = 0; i < SAMPLES; i++) {
                xs[i] = rng.nextInt(-2048, 2048);
                ys[i] = rng.nextInt(minY - 16, minY + height + 16);
                zs[i] = rng.nextInt(-2048, 2048);
            }

            // Java referencia.
            double[] ref = new double[SAMPLES];
            t0 = System.nanoTime();
            for (int i = 0; i < SAMPLES; i++) {
                ref[i] = finalDepthSafe(finalDensity).compute(OrganelliumDfClCompiler.contextAt(xs[i], ys[i], zs[i]));
            }
            long javaMs = (System.nanoTime() - t0) / 1_000_000;

            // GPU.
            // [DELTA] 2026-10-19: FALTABA `prepare()`. Sin esto `PROGRAMS` no tiene el programa y
            // `evalTree` devolvia null => el self-test fallaba y parecia un problema del compilador
            // DF (que en realidad compilaba perfecto). Diagnostico en G3c-diagnostico.md.
            OrganelliumGpuDfKernels.prepare(compiled);
            t0 = System.nanoTime();
            double[] gpu = OrganelliumGpuDfKernels.evalTree(compiled, xs, ys, zs);
            long gpuMs = (System.nanoTime() - t0) / 1_000_000;

            if (gpu == null) {
                LOGGER.error("[W-GPU G3c] FAIL - evalTree retorno null");
                return;
            }

            long mismatches = 0;
            int firstBad = -1;
            long catGpuZeroJavaNonZero = 0, catBothZero = 0, catBothNonZeroDiff = 0, matched = 0;
            for (int i = 0; i < SAMPLES; i++) {
                boolean jz = ref[i] == 0.0;
                boolean gz = gpu[i] == 0.0;
                if (Double.doubleToRawLongBits(ref[i]) != Double.doubleToRawLongBits(gpu[i])) {
                    if (firstBad < 0) firstBad = i;
                    mismatches++;
                    if (gz && !jz) catGpuZeroJavaNonZero++;
                    else if (jz && gz) catBothZero++;
                    else catBothNonZeroDiff++;
                } else {
                    matched++;
                    if (jz) catBothZero++;
                }
            }
            LOGGER.info("[W-GPU G3c] categorias: match={} gpu0-javaNZ={} ambos0={} diffNZ={}",
                    matched, catGpuZeroJavaNonZero, catBothZero, catBothNonZeroDiff);

            // Probe C: puntos PROFUNDOS (y=-100): region constante del slide.
            int nDeep = 20;
            int[] dxs = new int[nDeep], dys = new int[nDeep], dzs = new int[nDeep];
            double[] dref = new double[nDeep];
            Random rngD = new Random(7);
            for (int i = 0; i < nDeep; i++) {
                dxs[i] = rngD.nextInt(-512, 512);
                dys[i] = -100;
                dzs[i] = rngD.nextInt(-512, 512);
                dref[i] = finalDepthSafe(finalDensity).compute(OrganelliumDfClCompiler.contextAt(dxs[i], -100, dzs[i]));
            }
            double[] dgpu = OrganelliumGpuDfKernels.evalTree(compiled, dxs, dys, dzs);
            long dmatch = 0;
            StringBuilder sbd = new StringBuilder();
            for (int i = 0; i < nDeep; i++) {
                if (dgpu != null && Double.doubleToRawLongBits(dref[i]) == Double.doubleToRawLongBits(dgpu[i])) dmatch++;
                if (i < 3) sbd.append(String.format(" (%.4f|%s)", dref[i], dgpu == null ? "n" : String.valueOf(dgpu[i])));
            }
            LOGGER.info("[W-GPU G3c] profundos: match={}/{} muestras:{}", dmatch, nDeep, sbd);

            // Probe D: initialDensityWithoutJaggedness.
            DensityFunction initDf = randomState.router().initialDensityWithoutJaggedness();
            var compiledInit = OrganelliumDfClCompiler.compile(initDf);
            int nInit = 2000;
            int[] ixs2 = new int[nInit], iys2 = new int[nInit], izs2 = new int[nInit];
            double[] iref = new double[nInit];
            for (int i = 0; i < nInit; i++) {
                ixs2[i] = rng.nextInt(-2048, 2048);
                iys2[i] = rng.nextInt(minY, minY + height);
                izs2[i] = rng.nextInt(-2048, 2048);
                iref[i] = finalDepthSafe(initDf).compute(OrganelliumDfClCompiler.contextAt(ixs2[i], iys2[i], izs2[i]));
            }
            double[] igpu = OrganelliumGpuDfKernels.evalTree(compiledInit, ixs2, iys2, izs2);
            long imatch = 0;
            if (igpu != null) {
                for (int i = 0; i < nInit; i++) {
                    if (Double.doubleToRawLongBits(iref[i]) == Double.doubleToRawLongBits(igpu[i])) imatch++;
                }
            }
            LOGGER.info("[W-GPU G3c] initialDensity: match={}/{}", imatch, nInit);

            // Probe A: arbol trivial en la misma sesion.
            var trivial = OrganelliumDfClCompiler.compile(
                    net.minecraft.world.level.levelgen.DensityFunctions.constant(3.5));
            double[] tg = OrganelliumGpuDfKernels.evalTree(trivial,
                    new int[]{xs[0], xs[1]}, new int[]{ys[0], ys[1]}, new int[]{zs[0], zs[1]});
            LOGGER.info("[W-GPU G3c] probe trivial: {} (esperado 3.5)",
                    tg == null ? "null" : "[" + tg[0] + ", " + tg[1] + "]");

            // Probe B: primeros pares con coords.
            for (int i = 0; i < 5; i++) {
                LOGGER.info("[W-GPU G3c] pt{} ({},{},{}) java={} gpu={}",
                        i, xs[i], ys[i], zs[i], ref[i], gpu[i]);
            }
            LOGGER.info("[W-GPU G3c] arbol overworld real: mismatches={}/{} | java={}ms ({}M/s) gpu={}ms ({}M/s)",
                    mismatches, SAMPLES, javaMs, SAMPLES / (javaMs * 1000.0),
                    gpuMs, SAMPLES / Math.max(1, gpuMs * 1000.0));
            if (mismatches > 0 && firstBad >= 0) {
                LOGGER.info("[W-GPU G3c] idx={} java={} gpu={}", firstBad, ref[firstBad], gpu[firstBad]);
            }
            if (mismatches == 0) {
                LOGGER.info("[W-GPU G3c] PASS - arbol overworld real BIT-EXACTO.");
            } else {
                LOGGER.error("[W-GPU G3c] FAIL - {} mismatches", mismatches);
            }
        } catch (Throwable t) {
            LOGGER.error("[W-GPU G3c] FAIL - {}", t.toString(), t);
        }
    }

    /** Identidad - placeholder para futuras sustituciones del arbol. */
    private static DensityFunction finalDepthSafe(DensityFunction df) {
        return df;
    }
}
