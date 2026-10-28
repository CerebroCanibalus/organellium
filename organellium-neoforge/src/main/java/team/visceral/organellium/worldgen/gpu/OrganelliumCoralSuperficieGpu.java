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

    /**
     * [DELTA] (2026-10-23) COMPILACION RAPIDA del kernel de superficies.
     *
     * <p><b>MEDIDO</b>: con los tipos de buffer correctos, el {@code clBuildProgram} OPTIMIZADO de
     * este kernel no converge: se mato a los <b>15 min con 8,8 GB</b> de RAM del host (con los tipos
     * mal, compilaba en 117 s porque el compilador abandonaba antes). {@code -cl-opt-disable} es el
     * equivalente al {@code enableNvidiaFastCompilation} que documenta el modulo OpenCL de C2ME
     * ("shader compilation is known to take a while", "extra memory outside of heap is expected").
     *
     * <p>El coste en EJECUCION de perder el optimizador va aparte: este flag en {@code false} deja el
     * build optimizado para el A/B.
     */
    private static final boolean OPT_RAPIDA = Boolean.parseBoolean(
            System.getProperty("organellium.coral.rinon.kernel.fast", "true"));

    /** [DELTA] El kernel: una columna del tablero por work-item, con salida temprana. */
    private static final String KERNEL = """
            __kernel void barrido_superficie(
                    const int qx0, const int qz0, const int nx, const int nz,
                    const int lado, const int nivelesY, const int yTop, const int paso,
                    const float umbral,
                    __global const uchar *allPerms,
                    __global const __REAL__ *allOxys,
                    __global const __REAL__ *allAmps,
                    __global const __REAL__ *leafParams,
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
                    // [DELTA] (2026-10-23) FUNCION DE DISPOSITIVO otra vez (con los tipos YA correctos): la
                    // version inlineada no converge en el optimizador (>15 min, 8,8 GB) y sin optimizador
                    // cuesta 27 s por celda. La funcion dejo el cuerpo del kernel pequeno y compilaba en 171 ms.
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
    /**
     * [DELTA] (2026-10-27) UNA COLA DEL CONTEXTO PROPIO POR HILO (requisito del LATIDO PLURAL):
     * una `cl_command_queue` no es thread-safe; con la cola unica, dos latidos encolaban/leian
     * en la misma cola (undefined behavior + lecturas cruzadas). El contexto si se comparte.
     */
    private static final ThreadLocal<Long> COLA_PROPIA_HILO = new ThreadLocal<>();

    private static long colaPropiaDe(OrganelliumGpuDevice dev) {
        Long c = COLA_PROPIA_HILO.get();
        if (c != null) {
            return c;
        }
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long cola = CL10.clCreateCommandQueue(ctxPropio, dev.device(), 0, err);
        if (cola == 0 || err.get(0) != CL10.CL_SUCCESS) {
            return 0L;
        }
        COLA_PROPIA_HILO.set(cola);
        return cola;
    }

    /**
     * [DELTA] (2026-10-27) KERNEL POR HILO: `cl_kernel` NO es thread-safe (los `clSetKernelArg`
     * escriben en el objeto kernel compartido -> dos latidos pondrían argumentos ajenos y el
     * enqueue del tercero vería basura). El programa si se comparte (inmutable tras build); el
     * kernel se clona UNA vez por (programa, hilo) y se reusa. (⌒‿⌒)
     */
    private static final ThreadLocal<java.util.HashMap<Long, Long>> KERN_HILO =
            new ThreadLocal<>();

    private static long kernelDelHilo(long prog) {
        java.util.HashMap<Long, Long> m = KERN_HILO.get();
        if (m == null) {
            m = new java.util.HashMap<>(4);
            KERN_HILO.set(m);
        }
        Long k = m.get(prog);
        if (k != null) {
            return k;
        }
        IntBuffer ke = BufferUtils.createIntBuffer(1);
        long kern = CL10.clCreateKernel(prog, "barrido_superficie", ke);
        if (kern == 0 || ke.get(0) != CL10.CL_SUCCESS) {
            return 0L;
        }
        m.put(prog, kern);
        return kern;
    }

    /**
     * [DELTA] (2026-10-24) POR QUE `enviar` NO ENCOLO (la ultima vez). El async devolvia null
     * en silencio y nadie lo contaba: tres corridas sin ejecutarse sin dejar sintoma.
     */
    private static volatile String ultimoMotivo = "nunca";

    /** [DELTA] El motivo del ultimo `enviar` que no encolo ("ok" si el ultimo si encolo). */
    public static String ultimoMotivo() {
        return ultimoMotivo;
    }

    private static synchronized boolean asegurarContexto(OrganelliumGpuDevice dev) {
        if (ctxPropio != 0) {
            return true;
        }
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long ctx = CL10.clCreateContext(null, dev.device(), null, 0L, err);
        if (ctx == 0 || err.get(0) != CL10.CL_SUCCESS) {
            LOGGER.warn("[W-GPU superficie] NO se pudo crear contexto propio (err={}): el barrido"
                    + " se queda en el camino por lotes", err.get(0));
            return false;
        }
        ctxPropio = ctx;
        LOGGER.info("[W-GPU superficie] contexto PROPIO creado (colas por hilo, aislado del motor)");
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
        long kern = kernelDelHilo(prog);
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
            long colaS = colaPropiaDe(dev);
            if (colaS == 0) {
                return 0;
            }
            int errKernel = CL10.clEnqueueNDRangeKernel(colaS, kern, 1, null, gws, lws,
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
            int errRead = CL10.clEnqueueReadBuffer(colaS, bufSalida, true, 0L, leido, null,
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
        // [DELTA] (2026-10-23) LANDMINE MEDIDA: el tipo de los parametros del kernel TIENE que ser el
        // de los buffers (aqui `float` con fp32 y `double` con fp64). Declararlos `double` con la
        // expresion en fp32 NO rompe el build (Clang lo trata como WARNING de punteros
        // incompatibles) pero en ejecucion lee double donde hay float => lecturas fuera de rango =>
        // `-5 CL_OUT_OF_RESOURCES`, que parece "el driver rechaza el kernel" y no lo es. Esta es la
        // tercera capa de la misma landmine que ya mordio en la salida y en el readback.
        String fuente = densidad.kernelSource
                + KERNEL.replace("__REAL__", densidad.fp32 ? "float" : "double");
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long prog = CL10.clCreateProgramWithSource(ctxPropio, new CharSequence[]{fuente}, err);
        if (prog == 0 || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateProgramWithSource(superficie) fallo (err="
                    + err.get(0) + ")");
        }
        PointerBuffer devs = MemoryUtil.memCallocPointer(1);
        devs.put(0, dev.device());
        String opciones = OPT_RAPIDA ? "-cl-opt-disable" : "";
        long tBuild = System.nanoTime();
        int buildErr = CL10.clBuildProgram(prog, devs, opciones, null, 0);
        MemoryUtil.memFree(devs);
        LOGGER.info("[W-GPU superficie] clBuildProgram: opciones='{}', {} ms", opciones,
                (System.nanoTime() - tBuild) / 1_000_000L);
        if (buildErr != CL10.CL_SUCCESS) {
            dev.logBuildError(prog, buildErr);
            throw new IllegalStateException("clBuildProgram(superficie) fallo (err="
                    + buildErr + ")");
        }
        // [DELTA] (2026-10-23) GUARDIAN DE TIPOS, PORTABLE: este driver NO entiende
        // `-Werror=...` (responde -11 "Don't understand command line argument"), asi que el aviso se
        // busca en el LOG del build, que se emite aunque el build tenga exito. Un "incompatible
        // pointer" compila y despues revienta con -5 en la lectura: es EXACTAMENTE lo que costo esta
        // caza, asi que si aparece se trata como error y no como aviso.
        String logBuild = logDeBuild(prog, dev);
        if (logBuild != null && logBuild.toLowerCase(java.util.Locale.ROOT).contains("incompatible")) {
            throw new IllegalStateException("[superficie] el programa COMPILO con punteros"
                    + " incompatibles (se leeria basura => -5 al leer). Log: " + logBuild);
        }
        if (logBuild != null && !logBuild.isBlank()) {
            LOGGER.info("[W-GPU superficie] log de build ({} chars)", logBuild.length());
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

    // ------------------------------------------------------------------ DOBLE BUFFER

    /**
     * [DELTA] (2026-10-23) UN BARRIDO EN VUELO (ver {@link #enviar}). Se cierra UNA vez con
     * {@link #recoger} (o {@link #abortar}), y mientras tanto el hilo esta LIBRE: es el cimiento del
     * pipeline de dos celdas.
     */
    public static final class Pendiente {
        private final OrganelliumCoralRinon.Tablero tablero;
        private final int[] salida;
        private final IntBuffer leido;
        private final long bufPrevios;
        private final long bufSalida;
        private final PointerBuffer evento;
        private final int n;
        private final long tEnvio;

        private Pendiente(OrganelliumCoralRinon.Tablero tablero, int[] salida, IntBuffer leido,
                          long bufPrevios, long bufSalida, PointerBuffer evento, int n) {
            this.tablero = tablero;
            this.salida = salida;
            this.leido = leido;
            this.bufPrevios = bufPrevios;
            this.bufSalida = bufSalida;
            this.evento = evento;
            this.n = n;
            this.tEnvio = System.nanoTime();
        }

        /** Columnas del tablero que se estan barriendo. */
        public int columnas() {
            return this.n;
        }

        /** Cuanto lleva en vuelo (para la sonda del pipeline). */
        public long msEnVuelo() {
            return (System.nanoTime() - this.tEnvio) / 1_000_000L;
        }
    }

    /**
     * [DELTA] (2026-10-23) <b>ENVIAR SIN ESPERAR</b>: el cimiento del doble buffer.
     *
     * <p>Hace lo mismo que {@link #barrido} hasta el dispatch, pero la lectura se encola
     * <b>NO BLOQUEANTE</b> y se devuelve un {@link Pendiente}. El hilo queda libre para encolar o
     * computar otra cosa (otra celda) mientras la GPU barre; {@link #recoger} cierra el ciclo.
     *
     * <p><b>POR QUE NO SE PUEDE SOLAPAR DENTRO DE UNA CELDA</b> (leido en `ensamblarResidente`): las
     * 8 etapas son DEPENDIENTES (`superficies` -> tablas del rinon -> ... -> empaquetar), asi que el
     * unico solapamiento real es entre CELDAS. Esto es la mitad de ese pipeline.
     *
     * @return el pendiente, o {@code null} si no hay GPU / el arbol pide columnas (misma politica que
     *         {@link #barrido}, que devuelve 0)
     */
    public static Pendiente enviar(OrganelliumGpuDevice dev,
                                   OrganelliumDfClCompiler.Compiled densidad,
                                   OrganelliumCoralRinon.Tablero tablero,
                                   int yTop, int paso, float umbral) {
        if (densidad == null || !dev.isAvailable()) {
            ultimoMotivo = "sinDensidadONoGpu";
            return null;
        }
        if (!asegurarContexto(dev)) {
            ultimoMotivo = "sinContextoPropio";
            return null;
        }
        if (densidad.columnSlots > 0) {
            ultimoMotivo = "columnSlots=" + densidad.columnSlots;
            return null;   // `cache2d` sin `colScratch`: el -5 de siempre; se usa el camino por lotes
        }
        ultimoMotivo = "ok";
        // [DELTA] (2026-10-24) Hito de ENTRADA (diagnostico): `enviar` es no-bloqueante por
        // diseno pero mide 30 s por celda; esto separa [programa+buffers+args+enqueue] de [read].
        long ePre = System.nanoTime();
        long t0 = System.nanoTime();
        long[] pk = programaDe(dev, densidad);
        long msBuild = (System.nanoTime() - t0) / 1_000_000L;
        long kern = kernelDelHilo(pk[0]);
        long colaE = colaPropiaDe(dev);
        if (pk[0] == 0 || kern == 0 || colaE == 0) {
            return null;
        }
        IntBuffer err = BufferUtils.createIntBuffer(1);
        int n = tablero.columnas();
        int[] previos = new int[n];
        java.util.Arrays.fill(previos, Integer.MIN_VALUE);
        for (int i = 0; i < n; i++) {
            if (tablero.esquinero(i)) {
                previos[i] = 0;
            }
        }
        ByteBuffer bb = BufferUtils.createByteBuffer(n * 4);
        bb.asIntBuffer().put(previos);
        long bufPrevios = CL10.clCreateBuffer(ctxPropio,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
        long bufSalida = CL10.clCreateBuffer(ctxPropio, (long) CL10.CL_MEM_WRITE_ONLY,
                (long) n * 4L, err);
        GpuPeajes.buffers(2);   // [DELTA] 28/10 peaje: 2 buffers por celda del barrido (x_x)
        if (bufPrevios == 0 || bufSalida == 0 || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(superficie/enviar) fallo (err="
                    + err.get(0) + ")");
        }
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
            throw new IllegalStateException("clSetKernelArg(umbral/enviar) fallo (err=" + e1 + ")");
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
        lws.put(0, 1);   // LWS=1: medido, con 64 el driver da -5 (memoria privada por work-item)
        int errKernel = CL10.clEnqueueNDRangeKernel(colaE, kern, 1, null, gws, lws, null,
                null);
        MemoryUtil.memFree(gws);
        MemoryUtil.memFree(lws);
        long eEnq = System.nanoTime();
        if (errKernel != CL10.CL_SUCCESS) {
            LOGGER.error("[W-GPU superficie] ENVIAR: el enqueue fallo con {} ({} columnas,"
                    + " build {} ms)", errKernel, n, msBuild);
            CL10.clReleaseMemObject(bufPrevios);
            CL10.clReleaseMemObject(bufSalida);
            return null;
        }
        // LA LECTURA NO BLOQUEANTE, con EVENTO: es lo que permite solapar con la celda siguiente.
        IntBuffer leido = BufferUtils.createIntBuffer(n);
        PointerBuffer evento = MemoryUtil.memCallocPointer(1);
        int errRead = CL10.clEnqueueReadBuffer(colaE, bufSalida, false, 0L, leido, null,
                evento);
        GpuPeajes.lectura((long) n * 4L, 0L);   // [DELTA] 28/10 peaje (x_x)
        if (OrganelliumCoralCuadro.PROFILING) {
            long eRead = System.nanoTime();
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                    "[W-GPU superficie] repartoEnviar pre={}ms read={}ms",
                    (eEnq - ePre) / 1_000_000L, (eRead - eEnq) / 1_000_000L);
        }
        if (errRead != CL10.CL_SUCCESS) {
            LOGGER.error("[W-GPU superficie] ENVIAR: la lectura NO BLOQUEANTE fallo con {}"
                    + " ({} columnas)", errRead, n);
            MemoryUtil.memFree(evento);
            CL10.clReleaseMemObject(bufPrevios);
            CL10.clReleaseMemObject(bufSalida);
            return null;
        }
        return new Pendiente(tablero, new int[n], leido, bufPrevios, bufSalida, evento, n);
    }

    /**
     * [DELTA] (2026-10-23) RECOGER: espera al evento, marca el tablero y libera. Devuelve cuantas
     * columnas se cargaron (0 si fallo).
     */
    public static int recoger(Pendiente p) {
        if (p == null) {
            return 0;
        }
        int cargadas = 0;
        try {
            long tEsp = GpuPeajes.t0();
            int err = CL10.clWaitForEvents(p.evento);
            GpuPeajes.espera(tEsp);   // [DELTA] 28/10 peaje: la espera del barrido (x_x)
            if (err != CL10.CL_SUCCESS) {
                LOGGER.error("[W-GPU superficie] RECOGER: clWaitForEvents fallo con {} ({} ms en"
                        + " vuelo, {} columnas)", err, p.msEnVuelo(), p.n);
                return 0;
            }
            p.leido.get(p.salida);
            for (int i = 0; i < p.n; i++) {
                if (p.salida[i] != Integer.MIN_VALUE) {
                    p.tablero.marcarIndice(i, p.salida[i]);
                    cargadas++;
                }
            }
        } finally {
            MemoryUtil.memFree(p.evento);
            CL10.clReleaseMemObject(p.bufPrevios);
            CL10.clReleaseMemObject(p.bufSalida);
        }
        return cargadas;
    }

    /** [DELTA] (2026-10-23) Tirar un pendiente sin recogerlo (libera; para el camino de error). */
    public static void abortar(Pendiente p) {
        if (p == null) {
            return;
        }
        try {
            CL10.clWaitForEvents(p.evento);
        } catch (Throwable t) {
            // da igual: se libera igualmente
        }
        MemoryUtil.memFree(p.evento);
        CL10.clReleaseMemObject(p.bufPrevios);
        CL10.clReleaseMemObject(p.bufSalida);
    }

    /**
     * [DELTA] (2026-10-23) El log del build (aunque haya tenido exito). Es la unica senal portable de
     * los WARNINGS del compilador de OpenCL, y entre ellos esta el que costo la caza del `-5`: un
     * puntero incompatible entre el kernel y las funciones.
     */
    private static String logDeBuild(long prog, OrganelliumGpuDevice dev) {
        ByteBuffer log = BufferUtils.createByteBuffer(65536);
        PointerBuffer ret = MemoryUtil.memCallocPointer(1);
        try {
            int err = CL10.clGetProgramBuildInfo(prog, dev.device(), CL10.CL_PROGRAM_BUILD_LOG,
                    log, ret);
            if (err != CL10.CL_SUCCESS) {
                return null;
            }
            int n = (int) Math.min(ret.get(0), 65536);
            if (n <= 1) {
                return null;
            }
            byte[] lb = new byte[n];
            log.get(lb);
            return new String(lb, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return null;
        } finally {
            MemoryUtil.memFree(ret);
        }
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
