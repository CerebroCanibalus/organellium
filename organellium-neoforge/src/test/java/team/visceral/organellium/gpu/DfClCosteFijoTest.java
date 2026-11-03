// [DELTA] (2026-11-03) - Module: neoforge
//
// EL COSTE FIJO DE UN DISPATCH: cuanto es COLA y cuanto es KERNEL.
//
// POR QUE ESTE TEST. `GpuDispatchCostTest` mide el viaje completo (encolar + kernel + readback)
// y da 3,1 ms FIJOS por dispatch del arbol del tablero. Ese numero decide el plan entero: si el
// fijo es COLA, el arbol no importa y la cura es lotes mas grandes (region); si es KERNEL, la cura
// es el arbol. Los eventos de OpenCL ya existen (`GpuPerfil`): `dfEsperaNs` = lo que tarda el
// device en EMPEZAR y `dfGpuNs` = lo que dura el kernel. Este test los publica juntos.
//
// OJO: la cola tiene que crearse CON `CL_QUEUE_PROFILING_ENABLE` => el flag se fija en el bloque
// estatico, ANTES de que `GpuPerfil` se cargue (si no, ACTIVO es false y no hay timestamps).
package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import net.minecraft.world.level.levelgen.DensityFunction;

import static org.junit.jupiter.api.Assertions.assertNotNull;

class DfClCosteFijoTest {

    static {
        // Antes de cargar `GpuPerfil` (static final) y el compilador.
        System.setProperty("organellium.gpu.profiling", "true");
        System.setProperty("organellium.gpu.fp32", "true");
    }

    @Test
    void fijoContraMarginalDelArbolDelTablero() throws Exception {
        Assumptions.assumeTrue(team.visceral.organellium.worldgen.gpu
                .OrganelliumGpuDevice.get().isAvailable(), "sin GPU");

        var rs = GpuDispatchCostTest.overworldState();
        medir("tablero", rs.router().initialDensityWithoutJaggedness());
    }

    /** [DELTA] Un tamano grande y uno chico del MISMO arbol: separa FIJO de MARGINAL. (o_-) */
    private static void medir(String etiqueta, DensityFunction df) throws Exception {
        var c = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.compile(df);
        team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.prepare(c);
        long plazo = System.nanoTime() + 120_000_000_000L;
        while (!team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.listo(c)
                && System.nanoTime() < plazo) {
            Thread.sleep(50L);
        }
        Assumptions.assumeTrue(
                team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.listo(c),
                "el programa CL no llego en 120 s");

        int[] tamanos = {1024, 16384};
        for (int n : tamanos) {
            int[] xs = new int[n];
            int[] ys = new int[n];
            int[] zs = new int[n];
            java.util.Random r = new java.util.Random(1);
            for (int i = 0; i < n; i++) {
                xs[i] = r.nextInt(4096) - 2048;
                ys[i] = -64 + r.nextInt(384);
                zs[i] = r.nextInt(4096) - 2048;
            }
            // calentamiento
            for (int i = 0; i < 6; i++) {
                assertNotNull(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                        .evalTree(c, xs, ys, zs));
            }
            long e0 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .dfEsperaNs.get();
            long g0 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .dfGpuNs.get();
            long ev0 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .dfEventos.get();
            long[] t = new long[9];
            for (int i = 0; i < 9; i++) {
                long t0 = System.nanoTime();
                assertNotNull(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                        .evalTree(c, xs, ys, zs));
                t[i] = System.nanoTime() - t0;
            }
            java.util.Arrays.sort(t);
            long e1 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .dfEsperaNs.get();
            long g1 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .dfGpuNs.get();
            long ev1 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .dfEventos.get();
            long evs = Math.max(1, ev1 - ev0);
            System.out.printf("[%s] n=%d  pared p50=%.2f ms | esperaDevice=%.2f ms"
                            + " kernel=%.2f ms | fuera(encolar+leer+host)=%.2f ms  (eventos=%d)%n",
                    etiqueta, n, t[4] / 1e6, (e1 - e0) / 1e6 / evs, (g1 - g0) / 1e6 / evs,
                    t[4] / 1e6 - (e1 - e0) / 1e6 / evs - (g1 - g0) / 1e6 / evs, evs);
        }
    }
}
