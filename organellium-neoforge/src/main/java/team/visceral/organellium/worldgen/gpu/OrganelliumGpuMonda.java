// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;

/**
 * [DELTA] LA MONDA (el coral): el <b>volumen</b> bajo la corona (que bloque es roca y cual es
 * aire).
 *
 * <p>LA REGLA (en este orden):
 * <ol>
 *   <li>si la columna no tiene superficie (corona = -1) =&gt; aire;</li>
 *   <li>si el bloque esta <b>por encima</b> de la corona =&gt; aire;</li>
 *   <li>si el bloque esta en la <b>banda</b> (los {@code K} bloques justos bajo la corona)
 *       =&gt; <b>roca</b> (esta es la COHERENCIA: la superficie la decide la columna, no el
 *       bloque =&gt; sin "copos" ni bloques flotando en el borde);</li>
 *   <li>si no =&gt; la regla de <b>vanilla</b>: roca si la sustancia es positiva (las cavernas
 *       siguen cavando).</li>
 * </ol>
 *
 * <p>LA BANDA (K): con {@code K = 0} la monda es EXACTAMENTE la regla de vanilla (el terreno
 * nuevo seria el viejo, modulo el fp32). Con {@code K > 0} la superficie queda limpia (se cierra
 * la "franja" de bloques sueltos que deja el ruido alrededor del umbral) => **el terreno nuevo
 * es mas liso** (la calidad que pedia el General) y **el fp32 deja de molestar en el borde**
 * (la decision es por columna: un error de 1e-4 mueve la altura, no el bloque).
 *
 * <p>LA MONDA NO DICE QUE BLOQUE: solo "roca o aire" (un bit por bloque). El bloque concreto lo
 * pone el <b>riñon</b> (agua/lava) y las <b>reglas</b> (el suelo, la hierba...), y la
 * <b>escritura</b> lo empaqueta.
 */
public final class OrganelliumGpuMonda {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** El kernel: un bloque por work-item, la mascara de roca (0/1). */
    private static final String SRC = """
            #pragma OPENCL FP_CONTRACT OFF
            __kernel void monda(__global const float *field,
                                __global const float *beard,
                                __global const int *heights,
                                const int blocksX,
                                const int blocksY,
                                const int blocksZ,
                                const int banda,
                                const float threshold,
                                __global uchar *mascara) {
                int idx = get_global_id(0);
                if (idx >= blocksX * blocksY * blocksZ) return;
                int x = idx % blocksX;
                int y = (idx / blocksX) % blocksY;
                int z = idx / (blocksX * blocksY);
                int h = heights[x + blocksX * z];
                uchar solido = 0;
                if (h >= 0) {
                    if (y > h) {
                        solido = 0;                      // por encima de la corona: aire
                    } else if (y >= h - banda) {
                        solido = 1;                      // LA BANDA: la superficie coherente
                    } else {
                        float v = field[idx];
                        if (beard != 0) { v += beard[idx]; }   // la sustancia = medula + bigote
                        solido = (v > threshold) ? 1 : 0;        // la regla de vanilla
                    }
                }
                mascara[idx] = solido;
            }
            """;

    private OrganelliumGpuMonda() {
    }

    /**
     * [DELTA] La mascara de roca de la celda.
     *
     * @param field   la sustancia por bloque (la medula)
     * @param beard   el bigote (la correccion de la barba; null = no hay) => la sustancia
     *                 real es {@code field + beard}
     * @param heights la corona (una altura por columna)
     * @param banda   los bloques de la banda coherente (0 = la regla exacta de vanilla)
     * @param mascara salida: 1 = roca, 0 = aire (un byte por bloque)
     */
    public static void calcular(OrganelliumGpuDevice dev, float[] field, float[] beard,
                                 int[] heights, int blocksX, int blocksY, int blocksZ, int banda,
                                 double threshold, byte[] mascara) {
        long ctx = dev.context();
        long queue = dev.queue();
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long prog = CL10.clCreateProgramWithSource(ctx, new CharSequence[]{SRC}, err);
        if (prog == 0 || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateProgramWithSource fallo (err=" + err.get(0) + ")");
        }
        PointerBuffer devs = MemoryUtil.memCallocPointer(1);
        devs.put(0, dev.device());
        int buildErr = CL10.clBuildProgram(prog, devs, "", null, 0);
        MemoryUtil.memFree(devs);
        if (buildErr != CL10.CL_SUCCESS) {
            dev.logBuildError(prog, buildErr);
            throw new IllegalStateException("clBuildProgram(monda) fallo (err=" + buildErr + ")");
        }
        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = CL10.clCreateKernel(prog, "monda", kErr);
        if (kern == 0 || kErr.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateKernel(monda) fallo (err=" + kErr.get(0) + ")");
        }

        int n = blocksX * blocksY * blocksZ;
        ByteBuffer fieldBytes = BufferUtils.createByteBuffer(field.length * 4);
        fieldBytes.asFloatBuffer().put(field);
        ByteBuffer heightsBytes = BufferUtils.createByteBuffer(heights.length * 4);
        heightsBytes.asIntBuffer().put(heights);
        ByteBuffer outBytes = BufferUtils.createByteBuffer(n);

        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long bufField = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, fieldBytes, bErr);
        long bufHeights = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, heightsBytes, bErr);
        long bufBeard = 0;
        if (beard != null && beard.length > 0) {
            ByteBuffer beardBytes = BufferUtils.createByteBuffer(beard.length * 4);
            beardBytes.asFloatBuffer().put(beard);
            bufBeard = CL10.clCreateBuffer(ctx,
                    (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, beardBytes, bErr);
        }
        long bufOut = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_WRITE_ONLY, (long) n, bErr);
        if (bufField == 0 || bufHeights == 0 || bufOut == 0
                || (bufBeard == 0 && beard != null && beard.length > 0)
                || bErr.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(monda) fallo (err=" + bErr.get(0) + ")");
        }

        CL10.clSetKernelArg1p(kern, 0, bufField);
        CL10.clSetKernelArg1p(kern, 1, bufBeard);
        CL10.clSetKernelArg1p(kern, 2, bufHeights);
        CL10.clSetKernelArg1i(kern, 3, blocksX);
        CL10.clSetKernelArg1i(kern, 4, blocksY);
        CL10.clSetKernelArg1i(kern, 5, blocksZ);
        CL10.clSetKernelArg1i(kern, 6, banda);
        // OJO: el parametro del kernel es const FLOAT => clSetKernelArg1f (con 1d el umbral es basura).
        CL10.clSetKernelArg1f(kern, 7, (float) threshold);
        CL10.clSetKernelArg1p(kern, 8, bufOut);
        CL10.clSetKernelArg1i(kern, 9, n);

        PointerBuffer gws = MemoryUtil.memCallocPointer(1);
        gws.put(0, n);
        PointerBuffer lws = MemoryUtil.memCallocPointer(1);
        lws.put(0, 64);
        CL10.clEnqueueNDRangeKernel(queue, kern, 1, null, gws, lws, null,
                GpuPerfil.evento("monda"));
        CL10.clFinish(queue);
        MemoryUtil.memFree(gws);
        MemoryUtil.memFree(lws);

        CL10.clEnqueueReadBuffer(queue, bufOut, true, 0L, outBytes, null, null);
        outBytes.get(mascara);
        CL10.clReleaseMemObject(bufField);
        if (bufBeard != 0) {
            CL10.clReleaseMemObject(bufBeard);
        }
        CL10.clReleaseMemObject(bufHeights);
        CL10.clReleaseMemObject(bufOut);
        CL10.clReleaseMemObject(kern);
        CL10.clReleaseMemObject(prog);
    }

    /**
     * [DELTA] La referencia de CPU de la monda (la misma regla, en Java): la puerta y la verdad
     * para las decisiones que se tomen sobre la mascara.
     */
    public static byte[] calcularEnCpu(float[] field, float[] beard, int[] heights,
                                       int blocksX, int blocksY, int blocksZ, int banda,
                                       double threshold) {
        byte[] mascara = new byte[blocksX * blocksY * blocksZ];
        for (int z = 0; z < blocksZ; z++) {
            for (int x = 0; x < blocksX; x++) {
                int h = heights[x + blocksX * z];
                for (int y = 0; y < blocksY; y++) {
                    int idx = x + blocksX * (y + blocksY * z);
                    byte solido = 0;
                    if (h >= 0) {
                        if (y > h) {
                            solido = 0;
                        } else if (y >= h - banda) {
                            solido = 1;
                        } else {
                            float v = field[idx];
                            if (beard != null) { v += beard[idx]; }
                            solido = (v > threshold) ? (byte) 1 : (byte) 0;
                        }
                    }
                    mascara[idx] = solido;
                }
            }
        }
        return mascara;
    }
}
