package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;

import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.nio.ByteBuffer;

/**
 * [DELTA] (2026-10-26) ¿PAGA EL READBACK NO BLOQUEANTE?
 *
 * <p>POR QUE EXISTE (diagnostico del General): hoy hay **26 de 27** `clEnqueueReadBuffer`
 * BLOQUEANTES. En una cola in-order, una lectura bloqueante espera a TODO lo encolado antes.
 * `empaquetar` marcaba 27 ms de mediana con un kernel de 1 ms.
 *
 * <p>MIDE tres formas de traerse 1,05 MB (el tamano real de `bufLongs` de una celda):
 * <ul>
 *   <li><b>A</b>: read BLOQUEANTE (lo de hoy).</li>
 *   <li><b>B</b>: read NO BLOQUEANTE + `clWaitForEvents` (sin trabajo en medio).</li>
 *   <li><b>C</b>: read NO BLOQUEANTE + <b>2 ms de CPU</b> en medio + `clWaitForEvents`.</li>
 * </ul>
 *
 * <p>Si <b>C &lt; A</b>, el solape funciona: el hilo puede hacer el trabajo de la celda siguiente
 * mientras el dato viaja. Si B &gt; A, la espera no se elimina, solo se muda (el mismo error que
 * se midio al quitar `clFinish`).
 */
class ReadbackBenchTest {

    private static final int BYTES = 1_052_624;   // 384 secciones x 342 longs x 8 B
    private static final int REPS = 5;

    private static boolean gpu() {
        try {
            return OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    @Test
    void noBloqueanteVsBloqueante() {
        Assumptions.assumeTrue(gpu(), "sin GPU OpenCL");
        var dev = OrganelliumGpuDevice.get();
        long ctx = dev.context();
        long queue = dev.queue();

        ByteBuffer origen = BufferUtils.createByteBuffer(BYTES);
        for (int i = 0; i < BYTES / 8; i++) {
            origen.putLong(i * 2654435761L);
        }
        origen.flip();
        var err = BufferUtils.createIntBuffer(1);
        long bufDev = CL10.clCreateBuffer(ctx,
                CL10.CL_MEM_READ_WRITE | CL10.CL_MEM_COPY_HOST_PTR, origen, err);
        Assumptions.assumeTrue(bufDev != 0L && err.get(0) == CL10.CL_SUCCESS,
                "no se pudo crear el buffer de prueba");

        ByteBuffer normal = BufferUtils.createByteBuffer(BYTES);
        PointerBuffer evento = MemoryUtil.memAllocPointer(1);

        try {
            CL10.clEnqueueReadBuffer(queue, bufDev, true, 0L, normal, null, null);   // calentar

            long[] a = new long[REPS];
            long[] b = new long[REPS];
            long[] c = new long[REPS];
            for (int r = 0; r < REPS; r++) {
                long t0 = System.nanoTime();
                CL10.clEnqueueReadBuffer(queue, bufDev, true, 0L, normal, null, null);
                a[r] = (System.nanoTime() - t0) / 1_000L;

                long t1 = System.nanoTime();
                CL10.clEnqueueReadBuffer(queue, bufDev, false, 0L, normal, null, evento);
                CL10.clWaitForEvents(evento);
                b[r] = (System.nanoTime() - t1) / 1_000L;

                long t2 = System.nanoTime();
                CL10.clEnqueueReadBuffer(queue, bufDev, false, 0L, normal, null, evento);
                long hasta = System.nanoTime() + 2_000_000L;   // 2 ms de "trabajo"
                long giro = 0L;
                while (System.nanoTime() < hasta) {
                    giro++;
                }
                CL10.clWaitForEvents(evento);
                c[r] = (System.nanoTime() - t2) / 1_000L;
                if (giro == 0L) {
                    System.out.println("(giro imposible)");
                }
            }
            long ma = mediana(a);
            long mb = mediana(b);
            long mc = mediana(c);
            System.out.printf("[Readback] 1,05 MB  A bloqueante=%d us | B no-bloq+evento=%d us"
                    + " | C no-bloq+2ms CPU=%d us%n", ma, mb, mc);
            System.out.printf("[Readback] B/A=%.2f  C/A=%.2f  (C<A => el solape paga)%n",
                    mb / (double) ma, mc / (double) ma);
        } finally {
            MemoryUtil.memFree(evento);
            CL10.clReleaseMemObject(bufDev);
        }
    }

    private static long mediana(long[] v) {
        long[] c = v.clone();
        java.util.Arrays.sort(c);
        return c[c.length / 2];
    }
}
