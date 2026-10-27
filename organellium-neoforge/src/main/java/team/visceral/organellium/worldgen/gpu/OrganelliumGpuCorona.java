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
 * [DELTA] LA CORONA (el coral): el <b>campo de alturas</b> de la celda (una altura por columna).
 *
 * <p>QUE ES: en vez de decidir el bloque de cada posicion comparando la sustancia contra el
 * umbral (como hace vanilla, y por eso la superficie sale con "copos" de 1 bloque: el ruido
 * oscila alrededor del cero y deja huecos y bloques flotando), el coral decide <b>la altura de
 * la superficie de cada columna</b> y de ahi cuelga el volumen.
 *
 * <p>EL UMBRAL DE VANILLA ES EL SIGNO: la sustancia (el campo + la barba) es positiva =&gt; roca.
 * (La verdad: {@code NoiseChunk} construye {@code add(finalDensity, BeardifierMarker)} y el
 * acufiero convierte la sustancia en bloque; el signo es el umbral.)
 *
 * <p>POR QUE NO ES UNA BISECCION (correccion del diseno inicial): la densidad NO es monotona en
 * Y (hay cavernas), asi que la biseccion dariia una altura equivocada. El algoritmo honesto es
 * <b>el barrido desde arriba</b> (el mismo que hace vanilla al buscar el primer bloque solido):
 * el primer Y (de arriba abajo) con sustancia &gt; 0 es la altura de la columna.
 *
 * <p>LA BARBA (el bigote): la sustancia es el campo MAS la correccion de la barba (que la CPU
 * evalua solo dentro de las cajas de las estructuras). Aqui la barba entra como un buffer
 * opcional (null = 0) =&gt; la GPU sigue decidiendo.
 */
public final class OrganelliumGpuCorona {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** El kernel: una columna por work-item, el barrido desde arriba. */
    private static final String SRC = """
            #pragma OPENCL FP_CONTRACT OFF
            __kernel void corona(__global const float *field,
                                 __global const float *beard,
                                 const int blocksX,
                                 const int blocksY,
                                 const int blocksZ,
                                 const float threshold,
                                 __global int *heights) {
                int col = get_global_id(0);
                if (col >= blocksX * blocksZ) return;
                int x = col % blocksX;
                int z = col / blocksX;
                int h = -1;                      // -1 = la columna no tiene superficie
                for (int y = blocksY - 1; y >= 0; y--) {
                    int idx = x + blocksX * (y + blocksY * z);
                    float v = field[idx];
                    if (beard != 0) {
                        v += beard[idx];
                    }
                    if (v > threshold) {
                        h = y;
                        break;
                    }
                }
                heights[col] = h;
            }
            """;

    private OrganelliumGpuCorona() {
    }

    /**
     * [DELTA] Las alturas de las columnas de una celda.
     *
     * @param field  la sustancia por bloque (la medula): el indice es
     *               {@code x + blocksX*(y + blocksY*z)}
     * @param beard  la correccion de la barba (puede ser null)
     * @param heights salida: una altura por columna ({@code x + blocksX*z}), -1 si no hay
     *               superficie
     */
    public static void calcular(OrganelliumGpuDevice dev, float[] field, float[] beard,
                                 int blocksX, int blocksY, int blocksZ, double threshold,
                                 int[] heights) {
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
            throw new IllegalStateException("clBuildProgram(corona) fallo (err=" + buildErr + ")");
        }
        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = CL10.clCreateKernel(prog, "corona", kErr);
        if (kern == 0 || kErr.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateKernel(corona) fallo (err=" + kErr.get(0) + ")");
        }

        int n = blocksX * blocksZ;
        ByteBuffer fieldBytes = BufferUtils.createByteBuffer(field.length * 4);
        fieldBytes.asFloatBuffer().put(field);
        ByteBuffer beardBytes = null;
        if (beard != null) {
            beardBytes = BufferUtils.createByteBuffer(beard.length * 4);
            beardBytes.asFloatBuffer().put(beard);
        }
        ByteBuffer outBytes = BufferUtils.createByteBuffer(n * 4);

        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long bufField = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, fieldBytes, bErr);
        long bufBeard = 0;
        if (beardBytes != null) {
            bufBeard = CL10.clCreateBuffer(ctx,
                    (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, beardBytes, bErr);
        }
        long bufOut = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_WRITE_ONLY, (long) n * 4, bErr);
        if (bufField == 0 || bufOut == 0 || bErr.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(corona) fallo (err=" + bErr.get(0) + ")");
        }

        CL10.clSetKernelArg1p(kern, 0, bufField);
        CL10.clSetKernelArg1p(kern, 1, bufBeard);
        CL10.clSetKernelArg1i(kern, 2, blocksX);
        CL10.clSetKernelArg1i(kern, 3, blocksY);
        CL10.clSetKernelArg1i(kern, 4, blocksZ);
        // OJO: el parametro del kernel es const FLOAT => clSetKernelArg1f. Con 1d se escriben
        // 8 bytes en un hueco de 4 => el umbral es basura (la corona ve superficies por todas partes).
        CL10.clSetKernelArg1f(kern, 5, (float) threshold);
        CL10.clSetKernelArg1p(kern, 6, bufOut);
        CL10.clSetKernelArg1i(kern, 7, n);

        PointerBuffer gws = MemoryUtil.memCallocPointer(1);
        gws.put(0, n);
        PointerBuffer lws = MemoryUtil.memCallocPointer(1);
        lws.put(0, 64);
        CL10.clEnqueueNDRangeKernel(queue, kern, 1, null, gws, lws, null,
                GpuPerfil.evento("corona"));
        CL10.clFinish(queue);
        MemoryUtil.memFree(gws);
        MemoryUtil.memFree(lws);

        CL10.clEnqueueReadBuffer(queue, bufOut, true, 0L, outBytes.asIntBuffer(), null, null);
        outBytes.asIntBuffer().get(heights);
        CL10.clReleaseMemObject(bufField);
        if (bufBeard != 0) {
            CL10.clReleaseMemObject(bufBeard);
        }
        CL10.clReleaseMemObject(bufOut);
        CL10.clReleaseMemObject(kern);
        CL10.clReleaseMemObject(prog);
    }

    /**
     * [DELTA] La referencia de CPU de la corona (el mismo barrido, en Java): sirve de puerta y
     * de verdad para las decisiones que se tomen sobre las alturas.
     */
    public static int[] calcularEnCpu(float[] field, float[] beard,
                                      int blocksX, int blocksY, int blocksZ, double threshold) {
        int[] heights = new int[blocksX * blocksZ];
        for (int z = 0; z < blocksZ; z++) {
            for (int x = 0; x < blocksX; x++) {
                int h = -1;
                for (int y = blocksY - 1; y >= 0; y--) {
                    int idx = x + blocksX * (y + blocksY * z);
                    float v = field[idx] + (beard != null ? beard[idx] : 0.0f);
                    if (v > threshold) {
                        h = y;
                        break;
                    }
                }
                heights[x + blocksX * z] = h;
            }
        }
        return heights;
    }
}
