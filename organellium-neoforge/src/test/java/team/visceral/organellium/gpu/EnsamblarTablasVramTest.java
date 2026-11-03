// [DELTA] Organellium (2026-11-01) - Module: neoforge
package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralReglas;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-11-01) PUERTA DE LOS RUIDOS EN VRAM: `tablasEnConRuidos` (los ruidos se COPIAN en
 * el device desde el buffer del lote) da EXACTAMENTE lo mismo que `tablasEn` (los ruidos se suben
 * desde el host).
 *
 * <p>POR QUE ESTE GATE Y NO UNO DE PARIDAD CONTRA JAVA: la aritmetica del kernel no cambia (es el
 * mismo kernel, con los mismos 23 argumentos). Lo unico que cambia es DE DONDE salen los 3 buffers
 * de ruido. Entonces la pregunta no es "da lo mismo que la formula" (eso ya lo prueba
 * `EnsambleTablasGpuTest`) sino "da lo mismo que el camino de siempre", y eso se contesta con los
 * dos caminos y `assertArrayEquals` sobre los 5 buffers: es la unica forma de que un error de
 * offsets (bytes contra elementos, o un nodo corrido) no pase.
 *
 * <p>EL EVENTO SE PRUEBA DE VERDAD: el buffer del lote se llena con una copia que lleva su propio
 * `cl_event` y ese evento es el que se pasa en el `event_wait_list`. Si el camino no esperara, el
 * kernel podria leer el buffer antes de que la copia lo llenara y el test saldria distinto (o con
 * ceros). Con un `evento = 0` el test pasaria igual y no probaria la espera, asi que no se hace.
 */
class EnsamblarTablasVramTest {

    private static final int BX = 64;
    private static final int BZ = 64;
    private static final int QUART_X = BX / 4;
    private static final int CELDAS_X = BX / 16 + 1;
    private static final int CELDAS_Z = BZ / 16 + 1;
    private static final int NCOL = BX * BZ;
    private static final int NNODOS = 3;
    private static final int RPC = 5;
    private static final int BASE_X = 1024;
    private static final int BASE_Z = -640;

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void losRuidosEnVramDanLasMismasTablasQueEnElHost() throws Exception {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");

        Random r = new Random(20261101L);
        double[] gSup = new double[NCOL];
        double[] gSec = new double[NCOL];
        double[] jit = new double[NCOL];
        byte[] frio = new byte[NCOL];
        int[] alturas = new int[NCOL];
        double[] gNodos = new double[NNODOS * NCOL];
        for (int i = 0; i < NCOL; i++) {
            gSup[i] = r.nextDouble() * 2.0 - 1.0;
            gSec[i] = r.nextDouble() * 4.0 - 2.0;
            jit[i] = r.nextDouble() * 0.25;
            frio[i] = (byte) (r.nextInt(4) == 0 ? 1 : 0);
            alturas[i] = -1 + r.nextInt(120);
        }
        for (int i = 0; i < NNODOS * NCOL; i++) {
            gNodos[i] = r.nextDouble() * 2.0 - 1.0;
        }
        int celdasX = CELDAS_X;
        int celdasZ = CELDAS_Z;
        int celdaBaseX = BASE_X >> 4;
        int celdaBaseZ = BASE_Z >> 4;
        double[] esquinas = new double[celdasX * celdasZ];
        for (int i = 0; i < esquinas.length; i++) {
            esquinas[i] = r.nextDouble() * 128.0 - 16.0;
        }
        long[] mascaras = new long[6];
        for (int i = 0; i < mascaras.length; i++) {
            mascaras[i] = r.nextInt(1 << 12);
        }
        int[] quartIds = new int[NCOL];
        for (int i = 0; i < quartIds.length; i++) {
            quartIds[i] = r.nextInt(mascaras.length);
        }

        // EL CAMINO DE SIEMPRE (los ruidos por el host): es la REFERENCIA.
        long[] host = invocar("tablasEn", new Class<?>[]{
                        OrganelliumGpuDevice.class, double[].class, double[].class, double[].class,
                        double[].class, double[].class, int[].class, long[].class, byte[].class,
                        int[].class, int.class, int.class, int.class, int.class, int.class,
                        int.class, int.class, int.class, int.class, int.class, int.class},
                OrganelliumGpuDevice.get(), gSup, gSec, gNodos,
                jit, esquinas, quartIds, mascaras, frio, alturas,
                BASE_X, BASE_Z, BX, BZ, QUART_X, celdaBaseX, celdaBaseZ, celdasX,
                NNODOS, RPC, NCOL);
        assertNotNull(host, "tablasEn devolvio null (el test no probo el kernel)");

        // EL CAMINO NUEVO: el mismo contenido, concatenado en VRAM como lo deja el lote.
        long big = 0L;
        long copia = 0L;
        long evento = 0L;
        long[] vram = null;
        try {
            ByteBuffer plano = BufferUtils.createByteBuffer(
                    NCOL * 8 * 2 + NNODOS * NCOL * 8);
            plano.asDoubleBuffer().put(gSup);
            plano.position(NCOL * 8);
            plano.asDoubleBuffer().put(gSec);
            plano.position(NCOL * 8 * 2);
            plano.asDoubleBuffer().put(gNodos);
            plano.rewind();
            IntBuffer err = BufferUtils.createIntBuffer(1);
            big = CL10.clCreateBuffer(OrganelliumGpuDevice.get().context(),
                    CL10.CL_MEM_READ_WRITE | CL10.CL_MEM_COPY_HOST_PTR, plano, err);
            assertTrue(big != 0L && err.get(0) == CL10.CL_SUCCESS, "no se pudo crear el buffer");
            // [DELTA] Un evento REAL: la espera del `event_wait_list` es parte de lo que se prueba.
            // Sin esto, el camino podria no esperar y el test pasaria por suerte. (o_-)
            PointerBuffer ev = PointerBuffer.allocateDirect(1);
            copia = CL10.clCreateBuffer(OrganelliumGpuDevice.get().context(),
                    CL10.CL_MEM_READ_WRITE, 8L, err);
            assertTrue(copia != 0L && err.get(0) == CL10.CL_SUCCESS, "no se pudo crear el evento");
            int e = CL10.clEnqueueCopyBuffer(OrganelliumGpuDevice.get().queue(), big, copia,
                    0L, 0L, 8L, null, ev);
            assertTrue(e == CL10.CL_SUCCESS, "no se pudo encolar la copia del evento");
            evento = ev.get(0);

            int[] offBytes = new int[2 + NNODOS];
            offBytes[0] = 0;
            offBytes[1] = NCOL * 8;
            for (int i = 0; i < NNODOS; i++) {
                offBytes[2 + i] = (2 + i) * NCOL * 8;
            }
            vram = invocar("tablasEnConRuidos", new Class<?>[]{
                            OrganelliumGpuDevice.class, long.class, int[].class, long.class,
                            double[].class, double[].class, int[].class, long[].class,
                            byte[].class, int[].class, int.class, int.class, int.class, int.class,
                            int.class, int.class, int.class, int.class, int.class, int.class,
                            int.class},
                    OrganelliumGpuDevice.get(), big, offBytes, evento,
                    jit, esquinas, quartIds, mascaras, frio, alturas,
                    BASE_X, BASE_Z, BX, BZ, QUART_X, celdaBaseX, celdaBaseZ, celdasX,
                    NNODOS, RPC, NCOL);
            assertNotNull(vram, "tablasEnConRuidos devolvio null (el test no probo el kernel)");

            int[] profA = leerInts(host[0], NCOL);
            int[] profB = leerInts(vram[0], NCOL);
            float[] secA = leerFloats(host[1], NCOL);
            float[] secB = leerFloats(vram[1], NCOL);
            int[] minA = leerInts(host[2], NCOL);
            int[] minB = leerInts(vram[2], NCOL);
            long[] bitsA = leerLongs(host[3], NCOL);
            long[] bitsB = leerLongs(vram[3], NCOL);
            float[] ruiA = leerFloats(host[4], NCOL * RPC);
            float[] ruiB = leerFloats(vram[4], NCOL * RPC);

            int dif = 0;
            for (int i = 0; i < NCOL; i++) {
                if (profA[i] != profB[i] || minA[i] != minB[i] || bitsA[i] != bitsB[i]
                        || Float.compare(secA[i], secB[i]) != 0) {
                    if (dif < 6) {
                        System.out.printf("[tablas-vram] MISMATCH col=%d prof %d/%d min %d/%d"
                                        + " bits %d/%d sec %s/%s%n",
                                i, profB[i], profA[i], minB[i], minA[i], bitsB[i], bitsA[i],
                                secB[i], secA[i]);
                    }
                    dif++;
                }
            }
            for (int i = 0; i < NCOL * RPC; i++) {
                if (Float.compare(ruiA[i], ruiB[i]) != 0) {
                    if (dif < 12) {
                        System.out.printf("[tablas-vram] MISMATCH ruido i=%d %s/%s%n",
                                i, ruiB[i], ruiA[i]);
                    }
                    dif++;
                }
            }
            System.out.printf("[tablas-vram] cols=%d nodos=%d difs=%d%n", NCOL, NNODOS, dif);
            assertTrue(dif == 0, "los ruidos en VRAM cambian las tablas en " + dif);
            assertArrayEquals(profA, profB, "profundidad");
        } finally {
            for (long[] b : new long[][]{host, vram}) {
                if (b == null) {
                    continue;
                }
                for (long x : b) {
                    if (x != 0L) {
                        CL10.clReleaseMemObject(x);
                    }
                }
            }
            if (evento != 0L) {
                CL10.clReleaseEvent(evento);
            }
            if (copia != 0L) {
                CL10.clReleaseMemObject(copia);
            }
            if (big != 0L) {
                CL10.clReleaseMemObject(big);
            }
        }
    }

    private static long[] invocar(String nombre, Class<?>[] tipos, Object... args)
            throws Exception {
        Method m = OrganelliumCoralReglas.class.getDeclaredMethod(nombre, tipos);
        m.setAccessible(true);
        return (long[]) m.invoke(null, args);
    }

    private static int[] leerInts(long buf, int n) {
        IntBuffer out = BufferUtils.createIntBuffer(n);
        CL10.clEnqueueReadBuffer(OrganelliumGpuDevice.get().queue(), buf, true, 0L, out, null,
                null);
        int[] r = new int[n];
        out.get(r);
        return r;
    }

    private static long[] leerLongs(long buf, int n) {
        ByteBuffer bb = BufferUtils.createByteBuffer(n * 8);
        CL10.clEnqueueReadBuffer(OrganelliumGpuDevice.get().queue(), buf, true, 0L, bb, null,
                null);
        LongBuffer lb = bb.asLongBuffer();
        long[] r = new long[n];
        lb.get(r);
        return r;
    }

    private static float[] leerFloats(long buf, int n) {
        ByteBuffer bb = BufferUtils.createByteBuffer(n * 4);
        CL10.clEnqueueReadBuffer(OrganelliumGpuDevice.get().queue(), buf, true, 0L, bb, null,
                null);
        FloatBuffer fb = bb.asFloatBuffer();
        float[] r = new float[n];
        fb.get(r);
        return r;
    }
}
