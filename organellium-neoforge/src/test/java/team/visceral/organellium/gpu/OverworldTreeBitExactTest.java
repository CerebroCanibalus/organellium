package team.visceral.organellium.gpu;

import net.minecraft.core.Holder;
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

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * W-GPU G3c: arbol overworld REAL bit-exacto + AISLAMIENTO AUTOMATICO de nodos.
 *
 * Test 1 (endToEnd): finalDensity completo, Java vs GPU, Report Cytoplasm.
 * Test 2 (isolate): si el end-to-end falla, desciende el arbol compilando cada
 * nodo standalone y comparando sobre las MISMAS coordenadas; retorna el primer
 * camino divergente (culpable mas profundo). Convierte la caceria del mismatch
 * en busqueda binaria de arbol en lugar de dias de vuelos manuales.
 */
class OverworldTreeBitExactTest {

    private static final long SEED = 1024L;

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Los registros worldgen son DINAMICOS (datapack): no viven en BuiltInRegistries.
     * Los bootstrapeamos manualmente con el patron datagen vanilla (buildPatch),
     * igual que hace VanillaRegistries pero solo con lo que RandomState necesita.
     */
    private static RandomState overworldState() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        // Patron EXACTO de RegistryPatchGenerator (datagen): el Cloner.Factory
        // necesita los codecs de TODOS los registros datapack registrados por NeoForge.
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

    /** Coordenadas worldgen realistas fijas (mismas para TODOS los nodos: comparable). */
    private static final int N = 4000;

    private static int[][] coords(long salt, int minY, int height) {
        Random rng = new Random(SEED ^ salt);
        int[] xs = new int[N], ys = new int[N], zs = new int[N];
        for (int i = 0; i < N; i++) {
            xs[i] = rng.nextInt(-2048, 2048);
            ys[i] = rng.nextInt(minY - 16, minY + height + 16);
            zs[i] = rng.nextInt(-2048, 2048);
        }
        return new int[][]{xs, ys, zs};
    }

    private static team.visceral.cytoplasm.parity.BitExact.Report evalStandalone(
            DensityFunction node, int[] xs, int[] ys, int[] zs) {
        var compiled = team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler.compile(node);
        team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels.prepare(compiled);
        double[] ref = new double[xs.length];
        for (int i = 0; i < ref.length; i++) {
            ref[i] = node.compute(team.visceral.organellium.impl.server.gpu.OrganelliumDfClCompiler
                    .contextAt(xs[i], ys[i], zs[i]));
        }
        double[] gpu = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDfKernels
                .evalTree(compiled, xs, ys, zs);
        assertNotNull(gpu, "evalTree null para " + node);
        var report = team.visceral.cytoplasm.parity.BitExact.compare(ref, gpu);
        // Dump forense del kernel de todo nodo divergente (analisis manual del CL).
        if (!report.isBitExact()) {
            try {
                String hash = Integer.toHexString(System.identityHashCode(node));
                java.nio.file.Path p = java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "dfcl-bad-" + hash + ".cl");
                java.nio.file.Files.writeString(p, compiled.kernelSource);
                System.out.println("kernel divergente dumpeado: " + p);
                int nans = 0;
                for (double v : gpu) if (Double.isNaN(v)) nans++;
                System.out.println("gpu NaN count: " + nans + "/" + gpu.length
                        + " | java NaN: "
                        + java.util.Arrays.stream(ref).filter(Double::isNaN).count());
            } catch (Exception ignored) {
            }
        }
        return report;
    }

    @Test
    void endToEndFinalDensityMatchesJavaBitExact() {
        Assumptions.assumeTrue(gpuAvailable(), "GPU no disponible - test omitido");
        var dev = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get();
        assertTrue(dev.runSelfTest(), "selftest fallo");

        RandomState rs = overworldState();
        DensityFunction fd = rs.router().finalDensity();

        int[][] c = coords(0xC0DE, -64, 384);

        var report = evalStandalone(fd, c[0], c[1], c[2]);
        System.out.println("OVERWORLD endToEnd: " + report);
        assertTrue(report.isBitExact(),
                "PARIDAD ROTA end-to-end: " + report + " -> correr isolateDivergentNode()");
    }

    /**
     * Descenso top-down: compila cada nodo standalone; si diverge, baja a sus hijos.
     * Imprime el CAMINO completo al primer culpable mas profundo.
     */
    @Test
    void isolateDivergentNode() {
        Assumptions.assumeTrue(gpuAvailable(), "GPU no disponible - test omitido");
        var dev = team.visceral.organellium.impl.server.gpu.OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev.runSelfTest(), "selftest fallo");

        RandomState rs = overworldState();
        DensityFunction fd = rs.router().finalDensity();
        int[][] c = coords(0xC0DE, -64, 384); // MISMAS coordenadas que endToEnd

        System.out.println("=== ISOLACION TOP-DOWN ===");
        String path = descend(fd, c, "");
        System.out.println("=== RESULTADO ===");
        if (path.isEmpty()) {
            System.out.println("arbol SIN divergencias detectadas en " + N + " puntos");
        } else {
            System.out.println("CAMINO DIVERGENTE:\n" + path);
        }
    }

    /** Retorna el camino al culpable o "" si este subarbol es bit-exacto. */
    private static String descend(DensityFunction node, int[][] c, String indent) {
        var r = evalStandalone(node, c[0], c[1], c[2]);
        String desc = describe(node);
        if (r.isBitExact()) {
            System.out.println(indent + "[OK ] " + desc);
            return "";
        }
        System.out.println(indent + "[BAD] " + desc + " -> " + r);

        List<DensityFunction> kids = children(node);
        if (kids.isEmpty()) {
            System.out.println(indent + "  HOJA CULPABLE");
            return indent + "CULPABLE (hoja): " + desc + "\n";
        }
        for (int i = 0; i < kids.size(); i++) {
            String sub = descend(kids.get(i), c, indent + "  ");
            if (!sub.isEmpty()) {
                return indent + "hijo#" + i + " de " + desc + "\n" + sub;
            }
        }
        // Todos los hijos exactos pero el nodo diverge: logica interna del nodo.
        return indent + "CULPABLE (logica interna, hijos OK): " + desc + "\n";
    }

    private static String describe(DensityFunction f) {
        return f.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(f));
    }

    /**
     * Hijos estructurales de un nodo: componentes record que son DensityFunction
     * o Holder que envuelve una. Los wrappers no-record se cubren con getters
     * conocidos de 1.21.1 via reflexion best-effort.
     */
    static List<DensityFunction> children(DensityFunction f) {
        List<DensityFunction> out = new ArrayList<>();
        Class<?> k = f.getClass();
        if (k.isRecord()) {
            for (RecordComponent rc : k.getRecordComponents()) {
                try {
                    Object v = rc.getAccessor().invoke(f);
                    collect(out, v);
                } catch (Throwable ignored) {
                }
            }
        } else {
            for (String m : new String[]{"function", "wrapped", "input", "argument",
                    "original", "value", "left", "right", "first", "second"}) {
                try {
                    var meth = k.getMethod(m);
                    collect(out, meth.invoke(f));
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    private static void collect(List<DensityFunction> out, Object v) {
        if (v instanceof DensityFunction df) {
            out.add(df);
        } else if (v instanceof Holder<?> h && h.value() instanceof DensityFunction df) {
            out.add(df);
        }
    }
}
