// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * [DELTA] EL BARRIDO DE SUPERFICIES EN LA GPU, <b>una columna por work-item y con SALIDA
 * TEMPRANA</b>.
 *
 * <p><b>QUE SUSTITUYE</b>: la precarga vieja subia un lote de 53.361 puntos (3 arrays de
 * coordenadas = 640 KB) y evaluaba <b>los 49 niveles de todas las columnas a ciegas</b>, para
 * despues quedarse con el primero por columna en la CPU. Aqui:
 * <ul>
 *   <li>no se sube ni una coordenada: el kernel DEDUCE {@code (qx, qz)} de su indice con la
 *       geometria del tablero (4 ints);</li>
 *   <li>cada work-item baja por su columna y <b>PARA en el primer nivel</b> con densidad &gt;
 *       umbral (la mitad de abajo del mundo no se evalua) — que es exactamente lo que hace
 *       vanilla en su bucle de CPU ({@code NoiseChunk.computePreliminarySurfaceLevel});</li>
 *   <li>la salida es UN {@code int} por columna, escrito por INDICE del tablero.</li>
 * </ul>
 *
 * <p><b>POR QUE ES EXACTO</b>: mismo barrido (de arriba abajo, paso {@code cellHeight}), mismo
 * umbral ({@code 0.390625}) y misma funcion ({@code initialDensityWithoutJaggedness}). Y los puntos
 * que consulta caen en la RETICULA de la interpolacion (quart en X/Z, {@code cellHeight} en Y), que
 * es donde vanilla los consulta.
 *
 * <p><b>LA PRECISION</b>: f32, la firma declarada del coral. Aqui SI importa mas que en el campo,
 * porque la decision es un umbral duro: una columna cerca de 0,390625 puede caer de un lado o del
 * otro. Por eso la puerta {@code SuperficieGpuTest} compara contra el barrido de CPU (fp64) columna
 * a columna y <b>cuenta los desacuerdos</b> en vez de suponerlos.
 */
public final class OrganelliumCoralSuperficieGpu {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** [DELTA] El nombre de la funcion de dispositivo (el compilador lo emite con el). */
    private static final String FN = "sup_densidad";

    /** [DELTA] El kernel: una columna del tablero por work-item, con salida temprana. */
    private static final String KERNEL = """
            __kernel void barrido_superficie(
                    const int qx0, const int qz0, const int nx, const int nz,
                    const int lado, const int nivelesY, const int yTop, const int paso,
                    const float umbral,
                    __global const uchar *allPerms,
                    __global const double *allOxys,
                    __global const double *allAmps,
                    __global const float *leafParams,
                    __global const int *nivelesPrevios,
                    __global int *niveles) {
                int idx = get_global_id(0);
                if (idx >= nx * nz) { return; }
                if (nivelesPrevios[idx] != -2147483648) { return; }   // ya en el tablero
                int qx = qx0 + (idx % nx) * lado;
                int qz = qz0 + (idx / nx) * lado;
                int nivel = 2147483647;
                for (int k = 0; k < nivelesY; k++) {
                    int y = yTop - k * paso;
                    float v = (float)sup_densidad(qx, y, qz, allPerms, allOxys, allAmps,
                            leafParams, 0, 0, 0, 0);
                    if (v > umbral) { nivel = y; break; }
                }
                niveles[idx] = nivel;
            }
            """;

    /** [DELTA] El programa + kernel por arbol compilado (la fuente cambia con el). */
    private static final Map<OrganelliumDfClCompiler.Compiled, long[]> PROGRAMAS =
            new IdentityHashMap<>();

    private OrganelliumCoralSuperficieGpu() {
    }

    /**
     * [DELTA] Llena el tablero con el barrido de la GPU.
     *
     * @return cuantas columnas se calcularon (0 si no hay GPU: el llamador cae a la CPU)
     */
    public static int barrido(OrganelliumGpuDevice dev,
                              OrganelliumDfClCompiler.Compiled densidad,
                              OrganelliumCoralRinon.Tablero tablero,
                              int yTop, int paso, float umbral) {
        if (densidad == null || !dev.isAvailable()) {
            return 0;
        }
        long[] pk = programaDe(dev, densidad);
        long prog = pk[0];
        long kern = pk[1];
        if (prog == 0 || kern == 0) {
            return 0;
        }
        long ctx = dev.context();
        IntBuffer err = BufferUtils.createIntBuffer(1);
        int n = tablero.columnas();
        int[] previos = new int[n];
        java.util.Arrays.fill(previos, Integer.MIN_VALUE);
        for (int i = 0; i < n; i++) {
            int qx = tablero.qxDe(i);
            int qz = tablero.qzDe(i);
            if (tablero.esquinero(i)) {
                previos[i] = 0;   // cualquier cosa distinta del centinela: ya esta
            }
        }
        int[] salida = new int[n];
        ByteBuffer bb = BufferUtils.createByteBuffer(n * 4);
        bb.asIntBuffer().put(previos);

        long bufPrevios = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
        long bufSalida = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_WRITE_ONLY, (long) n * 4L, err);
        if (bufPrevios == 0 || bufSalida == 0 || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(superficie) fallo (err="
                    + err.get(0) + ")");
        }
        try {
            int a = 0;
            int argErr = CL10.clSetKernelArg1i(kern, a++, tablero.origenX());
            if (argErr != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clSetKernelArg(0) fallo (err=" + argErr + ")");
            }
            CL10.clSetKernelArg1i(kern, a++, tablero.origenZ());
            CL10.clSetKernelArg1i(kern, a++, tablero.nx());
            CL10.clSetKernelArg1i(kern, a++, tablero.nz());
            CL10.clSetKernelArg1i(kern, a++, tablero.lado());
            CL10.clSetKernelArg1i(kern, a++, tablero.nivelesY());
            CL10.clSetKernelArg1i(kern, a++, yTop);
            CL10.clSetKernelArg1i(kern, a++, paso);
            argErr = CL10.clSetKernelArg1f(kern, a++, umbral);
            if (argErr != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clSetKernelArg(umbral) fallo (err=" + argErr
                        + "): el kernel lo declara como float?");
            }
            argErr = CL10.clSetKernelArg1p(kern, a++, pk[2]);   // perms
            if (argErr != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clSetKernelArg(perms) fallo (err=" + argErr + ")");
            }
            CL10.clSetKernelArg1p(kern, a++, pk[3]);   // oxys
            CL10.clSetKernelArg1p(kern, a++, pk[4]);   // amps
            CL10.clSetKernelArg1p(kern, a++, pk[5]);   // leafParams
            CL10.clSetKernelArg1p(kern, a++, bufPrevios);
            CL10.clSetKernelArg1p(kern, a++, bufSalida);

            PointerBuffer gws = MemoryUtil.memCallocPointer(1);
            gws.put(0, ((long) n + 63L) / 64L * 64L);
            PointerBuffer lws = MemoryUtil.memCallocPointer(1);
            lws.put(0, 64);
            // [DELTA] (2026-10-23) LOS CODIGOS DE RETORNO SE MIRAN. El fallo de esta clase era que
            // el `clEnqueueNDRangeKernel` devolvia un error y se ignoraba: el buffer de salida se
            // quedaba a cero y el test lo leia como "nivel = 0". Un enqueue que falla en silencio
            // se ve como datos, no como error. (o_O)
            int errKernel = CL10.clEnqueueNDRangeKernel(dev.queue(), kern, 1, null, gws, lws,
                    null, null);
            int errFinish = CL10.clFinish(dev.queue());
            if (errFinish == -36) {
                // [DELTA] La cola se murio en el camino: se recrea y se re-lanza UNA vez.
                dev.recreateQueueIfBroken();
                errKernel = CL10.clEnqueueNDRangeKernel(dev.queue(), kern, 1, null, gws, lws,
                        null, null);
                errFinish = CL10.clFinish(dev.queue());
            }
            MemoryUtil.memFree(gws);
            MemoryUtil.memFree(lws);
            if (errKernel != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clEnqueueNDRangeKernel(barrido_superficie) fallo"
                        + " (err=" + errKernel + "); el kernel NO corrio");
            }
            if (errFinish != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clFinish(barrido_superficie) fallo (err="
                        + errFinish + ")");
            }

            IntBuffer leido = BufferUtils.createIntBuffer(n);
            CL10.clEnqueueReadBuffer(dev.queue(), bufSalida, true, 0L, leido, null, null);
            leido.get(salida);
        } finally {
            CL10.clReleaseMemObject(bufPrevios);
            CL10.clReleaseMemObject(bufSalida);
        }
        int cargadas = 0;
        for (int i = 0; i < n; i++) {
            if (previos[i] == Integer.MIN_VALUE) {
                tablero.marcarIndice(i, salida[i]);
                cargadas++;
            }
        }
        return cargadas;
    }

    /**
     * [DELTA] El programa del barrido: preludio + arbol + funcion de dispositivo + kernel. Los
     * buffers de las hojas son los del arbol (se suben UNA vez: `prepare` ya los tiene cacheados
     * para el camino de `evalTree`, pero aqui se usan los propios para no depender de su registro).
     */
    private static synchronized long[] programaDe(OrganelliumGpuDevice dev,
                                                  OrganelliumDfClCompiler.Compiled densidad) {
        long[] ya = PROGRAMAS.get(densidad);
        if (ya != null && ya[0] != 0) {
            return ya;
        }
        String fuente = densidad.kernelSource + KERNEL;
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long prog = CL10.clCreateProgramWithSource(dev.context(), new CharSequence[]{fuente}, err);
        if (prog == 0 || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateProgramWithSource(superficie) fallo (err="
                    + err.get(0) + ")");
        }
        PointerBuffer devs = MemoryUtil.memCallocPointer(1);
        devs.put(0, dev.device());
        int buildErr = CL10.clBuildProgram(prog, devs, "", null, 0);
        MemoryUtil.memFree(devs);
        if (buildErr != CL10.CL_SUCCESS) {
            dev.logBuildError(prog, buildErr);
            throw new IllegalStateException("clBuildProgram(superficie) fallo (err="
                    + buildErr + ")");
        }
        // [DELTA] (2026-10-23) EL BUILD DE ESTE PROGRAMA DEJA LA COLA MUERTA (err=-36).
        // POR QUE: el arbol de densidad entero como funcion de dispositivo es un binario grande y
        // el driver NVIDIA invalida la command queue (esta documentado en el javadoc de
        // `OrganelliumGpuDevice.recreateQueueIfBroken`, que existe justo para esto). Y el sintoma
        // enganya: `clEnqueueNDRangeKernel` devuelve EXITO en una cola muerta y el error solo
        // aparece en `clFinish` => el buffer de salida se queda a cero y parece "el kernel no
        // escribe". En lote, la cola muerta arrastraba a TODOS los tests de GPU. (o_O)
        dev.recreateQueueIfBroken();
        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = CL10.clCreateKernel(prog, "barrido_superficie", kErr);
        if (kern == 0 || kErr.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateKernel(barrido_superficie) fallo (err="
                    + kErr.get(0) + ")");
        }
        // REGLA (medida en el rinon): con fp32 las tablas de hojas viajan como FLOAT; con fp64,
        // como double. Mezclarlas es la landmine de siempre (el kernel lee otra cosa).
        long bufPerms = bufferBytes(dev.context(), densidad.perms, err);
        long bufOxys = densidad.fp32
                ? bufferFloats(dev.context(), aFloats(densidad.oxys), err)
                : bufferDoubles(dev.context(), densidad.oxys, err);
        long bufAmps = densidad.fp32
                ? bufferFloats(dev.context(), aFloats(densidad.amps), err)
                : bufferDoubles(dev.context(), densidad.amps, err);
        long bufLeaf = densidad.fp32
                ? bufferFloats(dev.context(), aFloats(densidad.leafParams), err)
                : bufferDoubles(dev.context(), densidad.leafParams, err);
        LOGGER.info("[W-GPU superficie] programa construido ({} chars, {} hojas)",
                fuente.length(), densidad.leafOrder.size());
        long[] out = new long[]{prog, kern, bufPerms, bufOxys, bufAmps, bufLeaf};
        PROGRAMAS.put(densidad, out);
        return out;
    }

    /** [DELTA] La funcion de dispositivo cacheada del {@code initialDensityWithoutJaggedness}. */
    private static final Map<Object, OrganelliumDfClCompiler.Compiled> FUNCIONES =
            new IdentityHashMap<>();

    public static synchronized OrganelliumDfClCompiler.Compiled funcion(
            net.minecraft.world.level.levelgen.NoiseRouter router) {
        if (router == null) {
            return null;
        }
        return FUNCIONES.computeIfAbsent(router, k -> OrganelliumDfClCompiler
                .compileDeviceFunction(router.initialDensityWithoutJaggedness(), FN, true));
    }

    private static long bufferBytes(long ctx, byte[] arr, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(1, arr.length));
        bb.put(arr);
        bb.position(0);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }

    private static float[] aFloats(double[] arr) {
        float[] out = new float[arr.length];
        for (int i = 0; i < arr.length; i++) {
            out[i] = (float) arr[i];
        }
        return out;
    }

    private static long bufferFloats(long ctx, float[] arr, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(4, arr.length * 4));
        bb.asFloatBuffer().put(arr);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }

    private static long bufferDoubles(long ctx, double[] arr, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(8, arr.length * 8));
        DoubleBuffer db = bb.asDoubleBuffer();
        db.put(arr);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }
}
