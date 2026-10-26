// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.lwjgl.BufferUtils;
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
 * [DELTA] (2026-10-26) PUERTA DE LA FUSION (B1, tablas de reglas): el kernel `ensamblar_tablas`
 * da lo mismo que la formula de Java, entrada por entrada.
 *
 * <p>POR QUE ASI (entradas sinteticas y no una celda del mundo): la parte HOST de
 * `tablasDeReglas` (bioma, frio, jitter) es la MISMA en los dos caminos por construccion
 * (`HostReglas`), asi que lo que hay que probar es la aritmetica del kernel: profundidad,
 * minSurfaceLevel (lerp2 + floor), pendiente, bits y ruidos. Con entradas deterministas se
 * prueba en cientos de columnas sin montar un mundo, y se comparan los 5 buffers completos.
 */
class EnsambleTablasGpuTest {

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
    void tablasDelDeviceIgualALaFormulaJava() throws Exception {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");

        Random r = new Random(20261026L);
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
        for (int i = 0; i < NNODOS; i++) {
            for (int c = 0; c < NCOL; c++) {
                gNodos[i * NCOL + c] = r.nextDouble() * 2.0 - 1.0;
            }
        }
        int quartZ = BZ / 4;
        int celdasX = CELDAS_X;
        int celdasZ = CELDAS_Z;
        int celdaBaseX = BASE_X >> 4;
        int celdaBaseZ = BASE_Z >> 4;
        double[] esquinas = new double[celdasX * celdasZ];
        for (int i = 0; i < esquinas.length; i++) {
            esquinas[i] = r.nextDouble() * 128.0 - 16.0;
        }
        // [DELTA] (2026-10-26) La mascara de biomas es `long` en la firma real (landmine #2:
        // 39 condiciones de bioma no caben en 32 bits). Este test pasaba `int[]` y llevaba tiempo
        // roto por eso (`NoSuchMethodException`): el gate de las tablas estaba MUERTO.
        long[] mascaras = new long[6];
        for (int i = 0; i < mascaras.length; i++) {
            mascaras[i] = r.nextInt(1 << 12);
        }
        // [DELTA] (2026-10-26) POR COLUMNA, no por quart. El kernel indexa `quartIds` con
        // `(wx-baseX) + bx*(wz-baseZ)` (ver la nota de `tablasReglasEnDispositivo`); el test lo
        // construia por quart (256 entradas) y el kernel leia hasta 4096 => lectura FUERA DE
        // RANGO y `mascaras[idBioma]` con basura => el kernel devolvia CERO en todo.
        int[] quartIds = new int[BX * BZ];
        for (int i = 0; i < quartIds.length; i++) {
            quartIds[i] = r.nextInt(mascaras.length);
        }

        // La referencia de Java: la MISMA formula que el kernel, columna a columna.
        int[] refProf = new int[NCOL];
        float[] refSec = new float[NCOL];
        int[] refMin = new int[NCOL];
        long[] refBits = new long[NCOL];
        float[] refRuidos = new float[NCOL * RPC];
        for (int z = 0; z < BZ; z++) {
            for (int x = 0; x < BX; x++) {
                int col = x + BX * z;
                int wx = BASE_X + x;
                int wz = BASE_Z + z;
                refProf[col] = (int) (gSup[col] * 2.75 + 3.0 + jit[col]);
                refSec[col] = (float) gSec[col];
                int celdaX = (wx >> 4) - celdaBaseX;
                int celdaZ = (wz >> 4) - celdaBaseZ;
                double s00 = esquinas[celdaZ * celdasX + celdaX];
                double s10 = esquinas[celdaZ * celdasX + celdaX + 1];
                double s01 = esquinas[(celdaZ + 1) * celdasX + celdaX];
                double s11 = esquinas[(celdaZ + 1) * celdasX + celdaX + 1];
                double l = Math.floor(net.minecraft.util.Mth.lerp2(
                        (double) (float) (wx & 15) / 16.0,
                        (double) (float) (wz & 15) / 16.0, s00, s10, s01, s11));
                refMin[col] = (int) l + refProf[col] - 8;
                int qi = (wx - BASE_X) + BX * (wz - BASE_Z);
                long mascara = mascaras[quartIds[qi]];
                int lx = wx & 15;
                int lz = wz & 15;
                int bX = (wx & ~15) - BASE_X;
                int bZ = (wz & ~15) - BASE_Z;
                int h1 = tope(alturas, bX + lx, bZ + Math.max(lz - 1, 0));
                int h2 = tope(alturas, bX + lx, bZ + Math.min(lz + 1, 15));
                boolean pend = h2 >= h1 + 4;
                if (!pend) {
                    int h3 = tope(alturas, bX + Math.max(lx - 1, 0), bZ + lz);
                    int h4 = tope(alturas, bX + Math.min(lx + 1, 15), bZ + lz);
                    pend = h3 >= h4 + 4;
                }
                // MISMA formula que el kernel: `outBits[col] = mascara | ((long) frio[col] << 40)
                // | (pend ? (1L << 41) : 0)`. El `<< 24` y el `1 << BIT_PENDIENTE` de antes eran
                // del formato viejo (32 bits): con la mascara en `long` el frio va al bit 40 y la
                // pendiente al 41.
                refBits[col] = mascara | ((long) (frio[col] & 0xFF) << 40)
                        | (pend ? (1L << OrganelliumCoralReglas.BIT_PENDIENTE) : 0L);
                for (int i = 0; i < RPC; i++) {
                    refRuidos[col * RPC + i] = i < NNODOS ? (float) gNodos[i * NCOL + col] : 0.0f;
                }
            }
        }

        Method m = OrganelliumCoralReglas.class.getDeclaredMethod("tablasEn",
                OrganelliumGpuDevice.class, double[].class, double[].class, double[].class,
                double[].class, double[].class, int[].class, long[].class, byte[].class,
                int[].class, int.class, int.class, int.class, int.class, int.class,
                int.class, int.class, int.class, int.class, int.class, int.class);
        m.setAccessible(true);
        long[] bufs = (long[]) m.invoke(null, OrganelliumGpuDevice.get(), gSup, gSec, gNodos,
                jit, esquinas, quartIds, mascaras, frio, alturas,
                BASE_X, BASE_Z, BX, BZ, QUART_X, celdaBaseX, celdaBaseZ, celdasX,
                NNODOS, RPC, NCOL);
        assertNotNull(bufs, "tablasEn devolvio null (el test no probo el kernel)");
        try {
            int[] prof = leerInts(bufs[0], NCOL);
            float[] sec = leerFloats(bufs[1], NCOL);
            int[] min = leerInts(bufs[2], NCOL);
            long[] bits = leerLongs(bufs[3], NCOL);
            float[] rui = leerFloats(bufs[4], NCOL * RPC);
            int dif = 0;
            for (int i = 0; i < NCOL; i++) {
                if (prof[i] != refProf[i] || min[i] != refMin[i] || bits[i] != refBits[i]
                        || Float.compare(sec[i], refSec[i]) != 0) {
                    if (dif < 6) {
                        System.out.printf("[tablas] MISMATCH col=%d prof %d/%d min %d/%d"
                                        + " bits %d/%d sec %s/%s%n",
                                i, prof[i], refProf[i], min[i], refMin[i], bits[i], refBits[i],
                                sec[i], refSec[i]);
                    }
                    dif++;
                }
            }
            for (int i = 0; i < NCOL * RPC; i++) {
                if (Float.compare(rui[i], refRuidos[i]) != 0) {
                    if (dif < 12) {
                        System.out.printf("[tablas] MISMATCH ruido i=%d %s/%s%n",
                                i, rui[i], refRuidos[i]);
                    }
                    dif++;
                }
            }
            System.out.printf("[tablas] cols=%d difs=%d%n", NCOL, dif);
            assertTrue(dif == 0, "el kernel de tablas difiere de la formula Java en " + dif);
            assertArrayEquals(refProf, prof, "profundidad");
        } finally {
            for (long b : bufs) {
                CL10.clReleaseMemObject(b);
            }
        }
    }

    private static int tope(int[] alturas, int x, int z) {
        if (x < 0 || z < 0 || x >= BX || z >= BZ) {
            return 0;
        }
        return alturas[x + BX * z] + 1;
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
