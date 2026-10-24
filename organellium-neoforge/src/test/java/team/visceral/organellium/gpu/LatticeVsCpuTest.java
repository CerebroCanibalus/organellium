// [DELTA] Organellium (2026-10-26) - Module: neoforge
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoral;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuRegionProducer;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) EL DIFERENCIAL DEL LATTICE (diagnostico): los valores del esqueleto
 * que sirve el productor (GPU, por region) contra la CPU (el filler vanilla evaluado nodo
 * a nodo) en la celda (8,0) de la seed 1024, la de la poza de la foto (178 67 53).
 *
 * <p>POR QUE: la paridad solo prueba la INTERPOLACION (misma lattice en ambos caminos);
 * nada prueba los VALORES del lattice. Un lattice cruzado (region de otra parte) da
 * desviaciones suaves de signo contrario = "muy baja y muy alta" por parches = la foto.
 * Tolerancia GENEROSA (0,5 absoluto): un cruce de region da errores de ordenes de magnitud;
 * el ruido fp32 ni se acerca.
 */
class LatticeVsCpuTest {

    private static final long SEED = 1024L;
    // Celda (8,0) en chunks = bloques x 128..191, z 0..63 (ahi esta el punto 178,53).
    private static final int START_X = 128;
    private static final int START_Z = 0;
    private static final int CELL_W = 4;
    private static final int CELL_H = 8;
    private static final int COUNT_Y = 48;
    private static final double TOLERANCIA = 0.5;

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void latticeGpuCoincideConCpuEnLaCeldaDeLaFoto() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lattice");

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
                provider.lookupOrThrow(Registries.NOISE), SEED);
        var params = OrganelliumCoralRinon.parametros(settings);
        int minYCell = params.minY() / CELL_H;

        var molde = new OrganelliumCoral.Cell(0, 0, minYCell, CELL_W, CELL_H, COUNT_Y);
        OrganelliumDfClCompiler.Compiled arbol =
                OrganelliumDfClCompiler.compileSlots(estado.router().finalDensity(),
                        molde.slotParams());
        Assumptions.assumeTrue(arbol != null, "no se pudo compilar el arbol en slots");

        java.util.List<OrganelliumDfClCompiler.Compiled> fillers = new java.util.ArrayList<>();
        for (DensityFunction f : arbol.fillerOrder) {
            fillers.add(OrganelliumDfClCompiler.compile(f, null, true));
        }
        Assumptions.assumeTrue(!fillers.isEmpty(), "el arbol no declaro fillers");

        int nx = 64 / CELL_W + 1;
        int ny = COUNT_Y + 1;
        int latSize = nx * ny * nx;
        System.out.printf("%n[lattice] fillers=%d latSize=%d minYCell=%d%n",
                fillers.size(), latSize, minYCell);

        // Bombear el productor hasta que sirva (pide sin bloquear, como el juego).
        long limite = System.nanoTime() + 120_000_000_000L;
        java.util.List<double[]> servidos = null;
        while (System.nanoTime() < limite) {
            OrganelliumGpuRegionProducer.requestAll(fillers, START_X, START_Z, CELL_W, CELL_H,
                    minYCell, COUNT_Y);
            servidos = new java.util.ArrayList<>(fillers.size());
            boolean todo = true;
            for (OrganelliumDfClCompiler.Compiled f : fillers) {
                double[] out = new double[latSize];
                if (!OrganelliumGpuRegionProducer.serveLattice(f, out, latSize, START_X, START_Z,
                        minYCell, CELL_H, CELL_W)) {
                    todo = false;
                    break;
                }
                servidos.add(out);
            }
            if (todo) {
                break;
            }
            servidos = null;
            try {
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Assumptions.assumeTrue(servidos != null, "el productor no sirvio el lattice en 120 s");

        // Referencia CPU: el filler vanilla en cada nodo (x = x0+i*cellW, y = y0+j*cellH).
        int y0 = minYCell * CELL_H;
        double peorGlobal = 0.0;
        String peorDonde = "";
        int nan = 0;
        for (int fi = 0; fi < fillers.size(); fi++) {
            DensityFunction f = arbol.fillerOrder.get(fi);
            OrganelliumDfClCompiler.Compiled compilado = fillers.get(fi);
            double[] gpu = servidos.get(fi);
            double peor = 0.0;
            String donde = "";
            int malos = 0;
            int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
            int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
            for (int idx = 0; idx < latSize; idx++) {
                int i = idx % nx;
                int k = (idx / nx) % nx;
                int j = idx / (nx * nx);
                int x = START_X + i * CELL_W;
                int y = y0 + j * CELL_H;
                int z = START_Z + k * CELL_W;
                double ref = f.compute(new DensityFunction.SinglePointContext(x, y, z));
                double v = gpu[idx];
                if (Double.isNaN(v) || Double.isInfinite(v)) {
                    nan++;
                    continue;
                }
                double err = Math.abs(v - ref);
                if (err > peor) {
                    peor = err;
                    donde = "filler=" + fi + " idx=" + idx + " (" + x + "," + y + "," + z
                            + ") gpu=" + v + " cpu=" + ref;
                }
                if (err > 0.1) {
                    malos++;
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y);
                    maxY = Math.max(maxY, y);
                    minZ = Math.min(minZ, z);
                    maxZ = Math.max(maxZ, z);
                }
            }
            System.out.printf("[lattice] filler %d (%s, columnSlots=%d): maxErr=%.6f nan=%d"
                            + " nodos>0.1=%d caja=[%d..%d,%d..%d,%d..%d] peor: %s%n",
                    fi, f.getClass().getSimpleName(), compilado.columnSlots, peor, nan, malos,
                    minX, maxX, minY, maxY, minZ, maxZ, donde);
            if (peor > peorGlobal) {
                peorGlobal = peor;
                peorDonde = donde;
            }
        }
        System.out.printf("[lattice] PEOR GLOBAL=%.6f en %s (nan totales=%d)%n",
                peorGlobal, peorDonde, nan);
        assertTrue(nan == 0, "el lattice GPU trae NaN/Infinito: " + nan + " nodos");
        assertTrue(peorGlobal <= TOLERANCIA,
                "el lattice GPU no coincide con la CPU (cruce de region?): maxErr=" + peorGlobal
                        + " en " + peorDonde);
    }
}
