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
                    float v = (float)(SUP_EXPR);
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
     * [DELTA] (2026-10-23) EL CONTEXTO PROPIO: este kernel NO comparte contexto ni cola con el resto
     * del motor.
     *
     * <p><b>POR QUE</b> (medido a golpes): el `clBuildProgram` de este programa (el arbol de densidad
     * entero como funcion de dispositivo) deja la command queue del dispositivo en
     * `CL_INVALID_COMMAND_QUEUE` (-36) y, peor, la recreacion in-place tambien falla (-9999) porque
     * el contexto queda tocado. Resultado: se cae el lote ENTERO de tests de GPU.
     *
     * <p>Con contexto propio el danio queda encerrado: si el build lo mata, el unico damnificado es
     * esta clase, que devuelve 0 y el llamador sigue por el camino por lotes (que funciona).
     */
    private static long ctxPropio;
    private static long colaPropia;

    private static synchronized boolean asegurarContexto(OrganelliumGpuDevice dev) {
        if (colaPropia != 0) {
            return true;
        }
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long ctx = CL10.clCreateContext(null, dev.device(), null, 0L, err);
        if (ctx == 0 || err.get(0) != CL10.CL_SUCCESS) {
            LOGGER.warn("[W-GPU superficie] NO se pudo crear contexto propio (err={}): el barrido"
                    + " se queda en el camino por lotes", err.get(0));
            return false;
        }
        long cola = CL10.clCreateCommandQueue(ctx, dev.device(), 0, err);
        if (cola == 0 || err.get(0) != CL10.CL_SUCCESS) {
            LOGGER.warn("[W-GPU superficie] NO se pudo crear la cola propia (err={})",
                    err.get(0));
            CL10.clReleaseContext(ctx);
            return false;
        }
        ctxPropio = ctx;
        colaPropia = cola;
        LOGGER.info("[W-GPU superficie] contexto y cola PROPIOS creados (aislados del motor)");
        return true;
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
        if (!asegurarContexto(dev)) {
            return 0;
        }
        // [DELTA] (2026-10-23) LA CAUSA DEL -5, DICHA: este arbol tiene `cache2d(...)` => el
        // compilador emite LECTURAS DE `colScratch` (el buffer de columnas). Si se pasa NULL (como
        // hacia esta clase), el kernel desreferencia NULL y el driver NO dice "segmentation fault":
        // dice `CL_OUT_OF_RESOURCES` (-5) en la lectura. El `rinon` ya rechaza estos arboles por lo
        // mismo. Aqui se dice en voz alta en vez de devolver un -5 mudo. (o_O)
        if (densidad.columnSlots > 0) {
            LOGGER.warn("[W-GPU superficie] el arbol pide {} slots de columna (`cache2d`) y este"
                    + " kernel no rellena `colScratch`: es la causa del -5. Se usa el camino por"
                    + " lotes, que si lo soporta.", densidad.columnSlots);
            return 0;
        }
        long t0 = System.nanoTime();
        long[] pk = programaDe(dev, densidad);
        long msBuild = (System.nanoTime() - t0) / 1_000_000L;
        long prog = pk[0];
        long kern = pk[1];
        if (prog == 0 || kern == 0) {
            return 0;
        }
        long ctx = ctxPropio;
        IntBuffer err = BufferUtils.createIntBuffer(1);
        int n = tablero.columnas();
        int[] previos = new int[n];
        java.util.Arrays.fill(previos, Integer.MIN_VALUE);
        for (int i = 0; i < n; i++) {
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
        int cargadas = 0;
        try {
            int a = 0;
            a = argI(kern, a, tablero.origenX(), "qx0");
            a = argI(kern, a, tablero.origenZ(), "qz0");
            a = argI(kern, a, tablero.nx(), "nx");
            a = argI(kern, a, tablero.nz(), "nz");
            a = argI(kern, a, tablero.lado(), "lado");
            a = argI(kern, a, tablero.nivelesY(), "nivelesY");
            a = argI(kern, a, yTop, "yTop");
            a = argI(kern, a, paso, "paso");
            int e1 = CL10.clSetKernelArg1f(kern, a++, umbral);
            if (e1 != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clSetKernelArg(umbral) fallo (err=" + e1 + ")");
            }
            a = argP(kern, a, pk[2], "perms");
            a = argP(kern, a, pk[3], "oxys");
            a = argP(kern, a, pk[4], "amps");
            a = argP(kern, a, pk[5], "leafParams");
            a = argP(kern, a, bufPrevios, "previos");
            a = argP(kern, a, bufSalida, "salida");

            PointerBuffer gws = MemoryUtil.memCallocPointer(1);
            gws.put(0, ((long) n + 63L) / 64L * 64L);
            PointerBuffer lws = MemoryUtil.memCallocPointer(1);
            // [DELTA] (2026-10-23) LWS=1, MEDIDO: con 64 el driver devuelve CL_OUT_OF_RESOURCES
            // (-5) en la lectura: el arbol de densidad mete arrays grandes en memoria PRIVADA por
            // work-item y 64 work-items por grupo no caben en los registros/memoria local. Con 1
            // el driver reparte los work-items como quiera y no hay restriccion de grupo.
            lws.put(0, 1);
            long tDispatch = System.nanoTime();
            int errKernel = CL10.clEnqueueNDRangeKernel(colaPropia, kern, 1, null, gws, lws,
                    null, null);
            MemoryUtil.memFree(gws);
            MemoryUtil.memFree(lws);
            if (errKernel != CL10.CL_SUCCESS) {
                LOGGER.error("[W-GPU superficie] el ENQUEUE fallo con {} ({} columnas, build {} ms)",
                        errKernel, n, msBuild);
                return 0;
            }
            // [DELTA] (2026-10-23) LA LECTURA BLOQUEANTE ES LA QUE MANDA.
            // POR QUE: `clFinish` devuelve -36 (CL_INVALID_COMMAND_QUEUE) en colas RECIEN creadas de
            // un contexto propio, donde no puede haber una cola invalida. La lectura bloqueante
            // espera la terminacion del kernel por contrato y ademas trae el dato => si ella
            // funciona, el -36 del finish es un artefacto que no hay que creerse. (o_O)
            IntBuffer leido = BufferUtils.createIntBuffer(n);
            int errRead = CL10.clEnqueueReadBuffer(colaPropia, bufSalida, true, 0L, leido, null,
                    null);
            long msDispatch = (System.nanoTime() - tDispatch) / 1_000_000L;
            if (errRead != CL10.CL_SUCCESS) {
                // [DELTA] (2026-10-23) EL RELOJ ES EL JUEZ: si el fallo llega a los ~2 s es el TDR de
                // Windows (el SO reinicia el dispositivo); si llega en milisegundos es que el driver
                // rechaza el LANZAMIENTO (pila/scratch del inliner). Son dos causas distintas y solo
                // se distinguen asi.
                LOGGER.error("[W-GPU superficie] la LECTURA fallo con {} tras {} ms de DISPATCH"
                        + " ({} columnas, build {} ms). {} Se cae al camino por lotes.",
                        errRead, msDispatch, n, msBuild,
                        msDispatch > 1500 ? "=> TDR DE WINDOWS (el SO mato el dispositivo)"
                                : "=> rechazo AL LANZAR (no es tiempo: es el kernel en si)");
                return 0;
            }
            leido.get(salida);
            if (SONDA.getAndIncrement() < 3) {
                int min = Integer.MAX_VALUE;
                int max = Integer.MIN_VALUE;
                for (int v : salida) {
                    if (v != Integer.MIN_VALUE) {
                        min = Math.min(min, v);
                        max = Math.max(max, v);
                    }
                }
                LOGGER.info("[W-GPU superficie] barrido OK: {} columnas, niveles de {} a {}"
                        + " (build {} ms, contexto propio)", n, min, max, msBuild);
            }
            for (int i = 0; i < n; i++) {
                if (previos[i] == Integer.MIN_VALUE) {
                    tablero.marcarIndice(i, salida[i]);
                    cargadas++;
                }
            }
        } finally {
            CL10.clReleaseMemObject(bufPrevios);
            CL10.clReleaseMemObject(bufSalida);
        }
        return cargadas;
    }

    /** [DELTA] Sonda: cuantos barridos ya se avisaron (throttle del log). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA =
            new java.util.concurrent.atomic.AtomicInteger();

    private static int argI(long kern, int a, int valor, String nombre) {
        int e = CL10.clSetKernelArg1i(kern, a, valor);
        if (e != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clSetKernelArg(" + nombre + ") fallo (err=" + e + ")");
        }
        return a + 1;
    }

    private static int argP(long kern, int a, long buf, String nombre) {
        int e = CL10.clSetKernelArg1p(kern, a, buf);
        if (e != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clSetKernelArg(" + nombre + ") fallo (err=" + e + ")");
        }
        return a + 1;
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
        long prog = CL10.clCreateProgramWithSource(ctxPropio, new CharSequence[]{fuente}, err);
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

        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = CL10.clCreateKernel(prog, "barrido_superficie", kErr);
        if (kern == 0 || kErr.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateKernel(barrido_superficie) fallo (err="
                    + kErr.get(0) + ")");
        }
        // REGLA (medida en el rinon): con fp32 las tablas de hojas viajan como FLOAT; con fp64,
        // como double. Mezclarlas es la landmine de siempre (el kernel lee otra cosa).
        long bufPerms = bufferBytes(ctxPropio, densidad.perms, err);
        long bufOxys = densidad.fp32
                ? bufferFloats(ctxPropio, aFloats(densidad.oxys), err)
                : bufferDoubles(ctxPropio, densidad.oxys, err);
        long bufAmps = densidad.fp32
                ? bufferFloats(ctxPropio, aFloats(densidad.amps), err)
                : bufferDoubles(ctxPropio, densidad.amps, err);
        long bufLeaf = densidad.fp32
                ? bufferFloats(ctxPropio, aFloats(densidad.leafParams), err)
                : bufferDoubles(ctxPropio, densidad.leafParams, err);
        // [DELTA] (2026-10-23) QUE CHILLE TAMBIEN EL TAMAÑO: el error real de este kernel es
        // CL_OUT_OF_RESOURCES (-5) y la causa tipica es la memoria PRIVADA por work-item. Aqui se
        // vuelca la fuente generada y se mide lo que declara en privado, para no volver a suponer.
        try {
            java.nio.file.Path destino = java.nio.file.Path.of("build", "dfcl-superficie.cl");
            java.nio.file.Files.createDirectories(destino.getParent());
            java.nio.file.Files.writeString(destino, fuente);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU superficie] no se pudo volcar la fuente: {}", t.toString());
        }
        int privado = 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("__private\\\\s+float\\\\s+vals\\\\[(\\\\d+)\\\\]").matcher(fuente);
        if (m.find()) {
            privado = Integer.parseInt(m.group(1));
        }
        LOGGER.info("[W-GPU superficie] programa construido ({} chars, {} hojas, vals[{}] privado)",
                fuente.length(), densidad.leafOrder.size(), privado);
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
                .compileExpression(router.initialDensityWithoutJaggedness(), "qx", "y", "qz", true));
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
