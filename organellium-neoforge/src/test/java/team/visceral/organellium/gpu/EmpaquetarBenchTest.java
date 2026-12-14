package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.lwjgl.BufferUtils;
import org.lwjgl.opencl.CL10;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.nio.LongBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) COSTE DEL KERNEL `empaquetar` EN UNA CELDA REAL.
 *
 * <p>POR QUE EXISTE: `empaquetar` es el techo del fill (135 ms de media, 751 de maximo) y su
 * arreglo es **estructural** (un work-group por seccion en vez de un work-item por seccion). Para
 * decidir si paga hay que medirlo sin arrancar el juego, y para no romper el mundo hay que
 * comprobar que el resultado es **el mismo** entre repeticiones.
 *
 * <p>MIDE: 1 calentamiento + 5 repeticiones sobre 64 x 384 x 64 = 1.572.864 bloques con 32
 * estados (bits=5 => 12 valores por `long`, 342 longs por seccion, 384 secciones).
 *
 * <p>AFIRMA: (a) el resultado no es nulo y (b) es **determinista** (las 5 repeticiones dan el
 * mismo `longs`). No afirma tiempos: un umbral de ms en una maquina compartida falla por el
 * vecino, no por el codigo. (⌒‿⌒)
 *
 * <p>A/B: `git stash` el cambio del kernel y volver a correr.
 */
class EmpaquetarBenchTest {

    private static final int BX = 64;
    private static final int BY = 384;
    private static final int BZ = 64;
    private static final int BITS = 5;
    private static final int ESTADOS = 32;
    private static final int REPS = 5;

    private static boolean gpu() {
        try {
            return OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void costeDelKernelEnUnaCelda() throws Exception {
        Assumptions.assumeTrue(gpu(), "sin GPU OpenCL");
        var dev = OrganelliumGpuDevice.get();

        // ids con estructura vertical (roca abajo, aire arriba) + variedad horizontal: es lo que
        // ve el kernel de verdad (una celda de 384 de alto con la superficie a y~80).
        byte[] ids = new byte[BX * BY * BZ];
        for (int z = 0; z < BZ; z++) {
            for (int y = 0; y < BY; y++) {
                for (int x = 0; x < BX; x++) {
                    int id;
                    if (y > 120) {
                        id = 0;                                   // aire
                    } else if (y > 100) {
                        id = 1 + ((x * 3 + z * 5) & 3);            // tierra/grava
                    } else {
                        id = 4 + ((x * 7 + y * 3 + z * 5) & 27);   // roca variada
                    }
                    ids[x + BX * (y + BY * z)] = (byte) id;
                }
            }
        }
        int[] vacio = new int[ESTADOS];
        int[] fluido = new int[ESTADOS];
        int[] tk = new int[ESTADOS];
        int[] tkf = new int[ESTADOS];
        vacio[0] = 1;       // aire
        fluido[0] = 0;
        for (int i = 1; i < ESTADOS; i++) {
            vacio[i] = 0;
            fluido[i] = 0;
        }

        var cons = OrganelliumCoralGpu.construccion(dev, BX, BY, BZ, BITS);
        OrganelliumCoralGpu.subirIds(dev, cons, ids);

        // Calentamiento (JIT del driver + primera compilacion del kernel si tocara).
        var cal = OrganelliumCoralGpu.empaquetar(dev, cons, BX, BY, BZ, vacio, fluido, tk, tkf);
        assertNotNull(cal, "empaquetar devolvio null");

        long[] ms = new long[REPS];
        long[][][] salidas = new long[REPS][][];
        for (int r = 0; r < REPS; r++) {
            long t0 = System.nanoTime();
            var emp = OrganelliumCoralGpu.empaquetar(dev, cons, BX, BY, BZ, vacio, fluido, tk, tkf);
            ms[r] = (System.nanoTime() - t0) / 1_000_000L;
            salidas[r] = emp.longs();
        }

        long[] ordenado = ms.clone();
        Arrays.sort(ordenado);
        System.out.println("[EmpaquetarCoste] bloques=" + (BX * BY * BZ)
                + " secciones=" + (BX / 16 * BY / 16 * BZ / 16)
                + " longs=" + cal.longsTotales()
                + " reps(ms)=" + Arrays.toString(ms)
                + " mediana=" + ordenado[REPS / 2] + " ms"
                + " min=" + ordenado[0] + " max=" + ordenado[REPS - 1]);
        System.out.println("[EmpaquetarCoste] uniformes="
                + java.util.Arrays.stream(cal.uniforme()).filter(u -> u >= 0).count()
                + "/" + cal.uniforme().length + " noAireTotal="
                + java.util.Arrays.stream(cal.noAire()).sum());

        for (int r = 1; r < REPS; r++) {
            assertTrue(java.util.Arrays.deepEquals(salidas[0], salidas[r]),
                    "el kernel NO es determinista (rep " + r + ")");
        }
    }
}
