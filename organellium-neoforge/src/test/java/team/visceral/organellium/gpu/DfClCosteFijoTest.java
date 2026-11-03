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
//
// [DELTA] (2026-11-03) Y OJO CON LO QUE **NO** SE FIJA AQUI: `organellium.gpu.fp32`. `FP32` es un
// `static final` que se lee UNA vez, asi que ponerlo en un bloque estatico de un test ENVENENA el
// JVM entero: si este test comparte JVM con `OverworldTreeBitExactTest` / `G3b1BitExactTest` (que
// comparan contra el camino Java en double), el kernel sale en fp32 y las tres puertas se ponen
// rojas por un motivo que no tiene nada que ver con lo que miden. Se midio el 2026-11-03: los tres
// bit-exactos fallaron SOLO cuando corrian en la misma tanda que este test, y pasaron en las tres
// tandas siguientes sin tocar el codigo. Para medir en el modo del coral, se pasa por fuera:
//   gradlew.bat :organellium-neoforge:test --tests "*DfClCosteFijoTest*" -Dorganellium.gpu.fp32=true
// (es el patron de la landmine 60: un fallo que depende de quien corrio antes.) (x_x)
package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import net.minecraft.world.level.levelgen.DensityFunction;

import static org.junit.jupiter.api.Assertions.assertNotNull;

class DfClCosteFijoTest {

    static {
        // Antes de cargar `GpuPerfil` (static final) y el compilador. (o_-)
        System.setProperty("organellium.gpu.profiling", "true");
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
            // [DELTA] (2026-11-03) QUEMAR EL RELOJ ANTES DE MEDIR. La GTX 1060 baja a ~139 MHz
            // cuando esta ociosa y tarda ~1 s en subir al boost: el MISMO binario del arbol del
            // tablero dio 106,87 / 25,22 / 22,20 ms en tres corridas seguidas segun lo que hubiera
            // corrido antes en la maquina. Sin quemar, un A/B de 7 % compara RELOJES, no codigo (y
            // un "3,5x peor" puede ser solo el reloj dormido). 2,5 s de kernel grande. (o_O)
            quemar(c);
            long e0 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .dfEsperaNs.get();
            long g0 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .dfGpuNs.get();
            long ev0 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .dfEventos.get();
            long[] t = new long[21];
            for (int i = 0; i < t.length; i++) {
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
            // [DELTA] (2026-11-03) MIN Y p50, no solo p50: la maquina tiene otro consumidor de 3D
            // (la terminal de esta sesion al 41 %) y las rafagas mueven el p50. El MIN es la
            // corrida menos contaminada = el coste del kernel. (o_O)
            System.out.printf("[%s] n=%d  pared MIN=%.2f p50=%.2f ms | esperaDevice=%.2f ms"
                            + " kernel=%.2f ms | fuera(encolar+leer+host)=%.2f ms  (eventos=%d)%n",
                    etiqueta, n, t[0] / 1e6, t[t.length / 2] / 1e6,
                    (e1 - e0) / 1e6 / evs, (g1 - g0) / 1e6 / evs,
                    t[t.length / 2] / 1e6 - (e1 - e0) / 1e6 / evs - (g1 - g0) / 1e6 / evs, evs);
        }
    }

    /** [DELTA] (2026-11-03) 2,5 s de kernel grande para que el reloj de la GPU este en boost. (o_O) */
    private static void quemar(team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                                       .Compiled c) {
        int n = 16384;
        int[] xs = new int[n];
        int[] ys = new int[n];
        int[] zs = new int[n];
        java.util.Random r = new java.util.Random(7);
        for (int i = 0; i < n; i++) {
            xs[i] = r.nextInt(8192) - 4096;
            ys[i] = -64 + r.nextInt(384);
            zs[i] = r.nextInt(8192) - 4096;
        }
        long fin = System.nanoTime() + 2_500_000_000L;
        int vueltas = 0;
        while (System.nanoTime() < fin) {
            assertNotNull(team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels
                    .evalTree(c, xs, ys, zs));
            vueltas++;
        }
        System.out.printf("[quemar] %d vueltas de %d puntos%n", vueltas, n);
    }
}
