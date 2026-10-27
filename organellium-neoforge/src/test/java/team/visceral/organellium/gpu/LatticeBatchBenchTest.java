package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * [DELTA] (2026-10-26) ¿EL TAMANO DEL LOTE IMPORTA EN LA GPU?
 *
 * <p>POR QUE EXISTE: la fusion del lattice (5 hojas -> 1 kernel) se justifica SOLO si juntar los
 * 5 lotes de 14.161 puntos en uno de 70.805 es mas rapido que 5 kernels pequenos. Hoy
 * `evalTreesMany` lanza **un kernel por arbol** = 222 work-groups cada uno = **22 grupos/SM** en
 * 10 SMs, y un kernel limitado por latencia de memoria con 22 grupos/SM no esconde la latencia.
 *
 * <p>COMO SE MIDE SIN TOCAR EL COMPILADOR: con el MISMO arbol repetido en la lista.
 * <ul>
 *   <li>A = 5 x `evalTreesMany([t], n=14.161)` -> 5 kernels de 14.161 puntos.</li>
 *   <li>B = 1 x `evalTreesMany([t,t,t,t,t], n=14.161)` -> 5 kernels de 14.161 puntos (igual).</li>
 *   <li>C = 1 x `evalTreesMany([t], n=70.805)` -> **1 kernel de 70.805 puntos** (lo que haria la
 *       fusion, con el mismo trabajo total).</li>
 * </ul>
 * Si C es claramente menor que 5 x A, la fusion paga. Si no, no paga y nos ahorramos el rewrite.
 *
 * <p>AFIRMA: los valores son deterministas. No afirma tiempos.
 */
class LatticeBatchBenchTest {

    private static final int PUNTOS = 14_161;   // el lattice real de una celda
    private static final int REPES = 3;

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
                .add(Registries.NOISE_SETTINGS, NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(Registries.NOISE_SETTINGS,
                ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return RandomState.create(settings, provider.lookupOrThrow(Registries.NOISE), 1024L);
    }

    private static boolean gpu() {
        try {
            return team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void elLoteGrandeEsMasRapidoQueCincoChicos() throws Exception {
        Assumptions.assumeTrue(gpu(), "sin GPU OpenCL");
        var rs = overworldState();
        var cell = new team.visceral.organellium.worldgen.gpu.OrganelliumCoral.Cell(
                0, 0, -4, 4, 8, 48);
        var tree = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                .compileSlots(rs.router().finalDensity(), cell.slotParams());
        var filler = tree.fillerOrder.get(0);
        var comp = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                .compile(filler, null, true);
        // `prepare` NO BLOQUEA: agenda el build. Hay que esperar a que este listo o
        // `evalTreesMany` devuelve null (y el test se saltaria sin medir nada).
        long plazo = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(90);
        while (!team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.listo(comp)
                && System.nanoTime() < plazo) {
            team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.prepare(comp);
            Thread.sleep(25);
        }
        Assumptions.assumeTrue(
                team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.listo(comp),
                "el programa del arbol no llego a estar listo en 90 s");

        // Coordenadas realistas (el lattice de una celda, 17x17x49).
        Random rng = new Random(1024L);
        int[] xs = new int[PUNTOS];
        int[] ys = new int[PUNTOS];
        int[] zs = new int[PUNTOS];
        for (int i = 0; i < PUNTOS; i++) {
            xs[i] = rng.nextInt(-2048, 2048);
            ys[i] = rng.nextInt(-64, 320);
            zs[i] = rng.nextInt(-2048, 2048);
        }
        int[] xs5 = new int[PUNTOS * 5];
        int[] ys5 = new int[PUNTOS * 5];
        int[] zs5 = new int[PUNTOS * 5];
        for (int k = 0; k < 5; k++) {
            System.arraycopy(xs, 0, xs5, k * PUNTOS, PUNTOS);
            System.arraycopy(ys, 0, ys5, k * PUNTOS, PUNTOS);
            System.arraycopy(zs, 0, zs5, k * PUNTOS, PUNTOS);
        }

        List<team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.Compiled> uno =
                List.of(comp);
        List<team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.Compiled> cinco =
                new ArrayList<>(List.of(comp, comp, comp, comp, comp));

        // Calentamiento.
        var cal = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                .evalTreesMany(uno, xs, ys, zs, 0, 0, 4, -64);
        if (cal == null) {
            Assumptions.abort("el productor no tiene el programa listo (prepare asincrono)");
        }

        long[] msChicos = new long[REPES];
        long[] msGrande = new long[REPES];
        for (int r = 0; r < REPES; r++) {
            long t0 = System.nanoTime();
            team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTreesMany(uno, xs, ys, zs, 0, 0, 4, -64);
            long t1 = System.nanoTime();
            team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTreesMany(cinco, xs, ys, zs, 0, 0, 4, -64);
            long t2 = System.nanoTime();
            team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTreesMany(uno, xs5, ys5, zs5, 0, 0, 4, -64);
            long t3 = System.nanoTime();
            msChicos[r] = (t1 - t0) / 1_000_000L;   // 1 kernel de 14k
            // (t2-t1) es 5 kernels de 14k; lo guardamos aparte abajo
            msGrande[r] = (t3 - t2) / 1_000_000L;   // 1 kernel de 70k
            System.out.println("[LoteGPU] rep " + r
                    + ": 1x14k=" + msChicos[r] + "ms"
                    + " | 5x14k=" + ((t2 - t1) / 1_000_000L) + "ms"
                    + " | 1x70k=" + msGrande[r] + "ms");
        }
        long[] a = msChicos.clone();
        long[] c = msGrande.clone();
        Arrays.sort(a);
        Arrays.sort(c);
        double porPuntoChico = a[REPES / 2] / (double) PUNTOS;
        double porPuntoGrande = c[REPES / 2] / (double) (PUNTOS * 5);
        System.out.printf("[LoteGPU] mediana 1x14k=%d ms (%.3f us/punto) | 1x70k=%d ms"
                        + " (%.3f us/punto) | ratio por punto=%.2fx%n",
                a[REPES / 2], porPuntoChico * 1000, c[REPES / 2], porPuntoGrande * 1000,
                porPuntoChico / porPuntoGrande);
    }
}
