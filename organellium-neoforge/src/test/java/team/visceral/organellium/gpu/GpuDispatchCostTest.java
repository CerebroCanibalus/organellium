package team.visceral.organellium.gpu;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * W-GPU G3c-wire perf: costo REAL de un dispatch del arbol overworld gigante.
 * Diagnostico del colapso de throughput GPU-ON (attempts 2824->190): si un
 * dispatch de 1225 esquinas cuesta decenas de ms bajo GPU_LOCK, el techo
 * serializado explica la caida 10x de generacion.
 */
class GpuDispatchCostTest {

    // Modo FP32 (W-GPU v2): fijar ANTES de que el compilador se cargue.
    static {
        System.setProperty("organellium.gpu.fp32", "true");
    }


    static RandomState overworldState() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        var base = net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(
                net.minecraft.core.registries.BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks.getDataPackRegistriesWithDimensions()
                .forEach(entry -> entry.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(net.minecraft.core.registries.Registries.NOISE,
                        net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(net.minecraft.core.registries.Registries.DENSITY_FUNCTION,
                        net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(net.minecraft.core.registries.Registries.NOISE_SETTINGS,
                        NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        var key = net.minecraft.resources.ResourceKey.create(
                net.minecraft.core.registries.Registries.NOISE_SETTINGS,
                net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(
                net.minecraft.core.registries.Registries.NOISE_SETTINGS).getOrThrow(key).value();
        return RandomState.create(settings,
                provider.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE), 1024L);
    }

    @Test
    void measureDispatchCost() {
        Assumptions.assumeTrue(team.visceral.organellium.worldgen.gpu
                .OrganelliumGpuDevice.get().isAvailable(), "sin GPU");
        RandomState rs = overworldState();
        DensityFunction fd = rs.router().finalDensity();

        long t0 = System.nanoTime();
        var compiled = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.compile(fd);
        System.out.printf("emision Java: %d ms (%d chars)%n",
                (System.nanoTime() - t0) / 1_000_000, compiled.kernelSource.length());

        t0 = System.nanoTime();
        team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.prepare(compiled);
        System.out.printf("prepare (build CL o cache): %d ms%n",
                (System.nanoTime() - t0) / 1_000_000);

        // [DELTA] (2026-10-26) `prepare` YA NO BLOQUEA: solo AGENDA el build en el hilo
        // `organellium-dfcl-builder` (landmine #8). El contrato real es "reintentar hasta que el
        // programa exista". Este test asumia lo contrario: `evalTree` devolvia null en la primera
        // vuelta del calentamiento y el assertNotNull reventaba sin decir por que (linea 81).
        // Ahora se espera `listo` con plazo finito y el fallo nombra la causa real. (⌒‿⌒)
        long plazo = System.nanoTime() + 120_000_000_000L;   // arbol gigante: hasta 2 min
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
                "el programa CL no llego en 120 s: el build async (organellium-dfcl-builder)"
                        + " no termino o fallo");

        // 1225 puntos = una tabla de esquinas de chunk (5x5x49)
        int n = 1225;
        int[] xs = new int[n], ys = new int[n], zs = new int[n];
        Random r = new Random(1);
        for (int i = 0; i < n; i++) {
            xs[i] = r.nextInt(4096) - 2048;
            ys[i] = -64 + r.nextInt(384);
            zs[i] = r.nextInt(4096) - 2048;
        }

        // calentamiento JIT
        for (int i = 0; i < 3; i++) {
            assertNotNull(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTree(compiled, xs, ys, zs));
        }

        long[] times = new long[8];
        for (int i = 0; i < 8; i++) {
            t0 = System.nanoTime();
            var out = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTree(compiled, xs, ys, zs);
            times[i] = System.nanoTime() - t0;
            assertNotNull(out);
        }
        java.util.Arrays.sort(times);
        System.out.printf("dispatch %d pts: p50=%d us max=%d us%n",
                n, times[3] / 1000, times[7] / 1000);

        // ESCALADO: mismo arbol con 8x puntos (10 chunks por dispatch). Si el costo es
        // FIJO por dispatch, 9800 pts ~ igual a 1225 pts => batching estilo C2ME viable.
        int n2 = n * 8;
        int[] xs2 = new int[n2], ys2 = new int[n2], zs2 = new int[n2];
        for (int c = 0; c < 8; c++) {
            for (int i = 0; i < n; i++) {
                xs2[c * n + i] = xs[i] + c * 64; // chunks vecinos
                ys2[c * n + i] = ys[i];
                zs2[c * n + i] = zs[i];
            }
        }
        for (int i = 0; i < 5; i++) {
            assertNotNull(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTree(compiled, xs2, ys2, zs2));
        }
        long[] t2 = new long[8];
        for (int i = 0; i < 8; i++) {
            t0 = System.nanoTime();
            var out = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTree(compiled, xs2, ys2, zs2);
            t2[i] = System.nanoTime() - t0;
            assertNotNull(out);
        }
        java.util.Arrays.sort(t2);
        System.out.printf("dispatch %d pts (8 chunks): p50=%d us%n", n2, t2[3] / 1000);
        double budgetUsPerChunk = 2_000_000.0 / 40; // 40 chunks/s => 2ms/chunk de presupuesto
        System.out.printf("presupuesto para 40 chunks/s x 2 tablas: %.0f us/dispatch%n",
                budgetUsPerChunk / 2);

        // [DELTA] (2026-11-03) EL ARBOL DEL TABLERO, que es el que se despacha en el camino
        // caliente (`precargarTablero` + `esperaFaltantes`). El numero de arriba es `finalDensity`,
        // que NO es el arbol del worldgen: medir el equivocado manda a optimizar lo que no corre.
        // Con los dos puntos (1225 y 9800) se separa el coste FIJO del MARGINAL por punto. (o_O)
        medida("tablero", rs.router().initialDensityWithoutJaggedness(), n, n2);
    }

    /** [DELTA] (2026-11-03) Coste FIJO + MARGINAL de un arbol: dos tamanos, misma forma. (o_-) */
    private static void medida(String etiqueta, DensityFunction df, int n, int n2) {
        var compiled = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.compile(df);
        team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.prepare(compiled);
        long plazo = System.nanoTime() + 120_000_000_000L;
        while (!team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.listo(compiled)
                && System.nanoTime() < plazo) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (!team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.listo(compiled)) {
            System.out.printf("[%s] el programa no llego en 120 s%n", etiqueta);
            return;
        }
        Random r = new Random(1);
        int[] xs = new int[n2];
        int[] ys = new int[n2];
        int[] zs = new int[n2];
        for (int i = 0; i < n2; i++) {
            xs[i] = r.nextInt(4096) - 2048;
            ys[i] = -64 + r.nextInt(384);
            zs[i] = r.nextInt(4096) - 2048;
        }
        for (int i = 0; i < 5; i++) {
            team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTree(compiled, java.util.Arrays.copyOf(xs, n),
                            java.util.Arrays.copyOf(ys, n), java.util.Arrays.copyOf(zs, n));
            team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTree(compiled, xs, ys, zs);
        }
        long p1 = mediana(compiled, xs, ys, zs, n);
        long p8 = mediana(compiled, xs, ys, zs, n2);
        double fijoUs = (p1 - (p8 - p1) / (n2 / (double) n - 1.0)) / 1000.0;
        double marginalNs = (p8 - p1) / (double) (n2 - n);
        System.out.printf("[%s] %d pts=%d us  %d pts=%d us  => FIJO=%.0f us + %.0f ns/punto"
                        + " (chars=%d memo=%d)%n",
                etiqueta, n, p1 / 1000, n2, p8 / 1000, fijoUs, marginalNs,
                compiled.kernelSource.length(), compiled.memoSlots);
    }

    private static long mediana(team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.Compiled c, int[] xs, int[] ys, int[] zs,
                                int n) {
        long[] t = new long[8];
        for (int i = 0; i < 8; i++) {
            long t0 = System.nanoTime();
            team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTree(c, java.util.Arrays.copyOf(xs, n), java.util.Arrays.copyOf(ys, n),
                            java.util.Arrays.copyOf(zs, n));
            t[i] = System.nanoTime() - t0;
        }
        java.util.Arrays.sort(t);
        return t[3];
    }
}
