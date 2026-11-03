// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import team.visceral.organellium.glue.config.OrganelliumFlags;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.opencl.CL12.*;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * [DELTA] W-GPU G3b-0: driver de ÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Â¡rboles DF compilados a CL.
 * EvalÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Âºa el MISMO ÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Â¡rbol compilado sobre arrays de coordenadas de bloque (int).
 */
public final class OrganelliumGpuDfKernels {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /**
     * [DELTA] GPU-R (2026-10-18): bytes por entrada de la SALIDA del kernel.
     *
     * <p><b>FUENTE UNICA DE VERDAD.</b> El compilador reemplaza {@code double}-&gt;{@code float}
     * en TODO el fuente cuando FP32 ({@code OrganelliumDfClCompiler:841}), incluido el puntero
     * de salida. Ese tipo decide DOS cosas que deben coincidir SIEMPRE: el tamano del buffer
     * ({@code clCreateBuffer}) y la vista de lectura del host.
     *
     * <p>Antes esto estaba duplicado como {@code n * 8L} + {@code asDoubleBuffer()}: en FP32 el
     * kernel escribia 4 B/entrada y el host leia 8 =&gt; los primeros valores eran pares de
     * floats reinterpretados y el resto la mitad virgen del buffer (ceros). Servia TERRENO
     * CORRUPTO in-game (96% mismatches). Gate: {@code GpuReadbackParityTest}.
     */
    public static int outputElementBytes() {
        return OrganelliumDfClCompiler.FP32 ? 4 : 8;
    }

    /**
     * [DELTA] (2026-10-21) El tamano del elemento de salida segun la precision DEL ARBOL.
     *
     * <p>La precision ahora es un PARAMETRO de la compilacion (el coral es fp32 por regla y el
     * camino viejo conserva su flag global) => el tipo de la salida lo decide
     * {@code Compiled.fp32}, NO el flag global: si no, el kernel fp32 escribe 4 B y el host lee
     * 8 => los valores salen reinterpretados (terreno corrupto; asi se rompio el 2026-08-28).
     */
    public static int outputElementBytes(boolean fp32) {
        return fp32 ? 4 : 8;
    }

    /** Tamano de buffer de salida para {@code n} entradas, segun el modo del proceso. */
    private static ByteBuffer allocOutput(int n) {
        return BufferUtils.createByteBuffer(n * outputElementBytes());
    }

    /**
     * [DELTA] (2026-10-21) El buffer del HOST con la precision DEL ARBOL.
     *
     * <p>TIENE que coincidir con el de la GPU (el `clEnqueueReadBuffer` exige el mismo tamano:
     * si no, CL_INVALID_VALUE = -30). Con el flag global se dimensionaba en 8 B/entrada
     * mientras la GPU escribia 4 => el readback fallaba y la region se descartaba.
     */
    private static ByteBuffer allocOutput(int n, boolean fp32) {
        return BufferUtils.createByteBuffer(n * outputElementBytes(fp32));
    }

    /** Lee la salida segun el tipo que el kernel ESCRIBIO (no el que suponemos). */
    public static double[] readOutput(ByteBuffer outBuf, int n) {
        return readOutput(outBuf, n, OrganelliumDfClCompiler.FP32);
    }

    /** [DELTA] (2026-10-21) Lee la salida segun la precision DEL ARBOL (ver outputElementBytes). */
    public static double[] readOutput(ByteBuffer outBuf, int n, boolean fp32) {
        double[] r = new double[n];
        if (fp32) {
            FloatBuffer f = outBuf.asFloatBuffer();
            for (int i = 0; i < n; i++) {
                r[i] = f.get(i);
            }
        } else {
            outBuf.asDoubleBuffer().get(r);
        }
        return r;
    }

    // FIX crash nativo (hs_err pid8576): el cache de un solo slot liberaba el
    // programa mientras otro worker aun lo usaba -> clCreateKernel sobre handle
    // muerto -> EXCEPTION_ACCESS_VIOLATION en OpenCL.dll. Ahora: mapa por fuente,
    // SIN releases durante la sesion (los programas viven hasta el fin del JVM).


    /** Serializa TODAS las llamadas CL de nuestro codigo (driver NVIDIA + concurrencia). */
    private static final Object GPU_LOCK = new Object();

    private static final AtomicBoolean buildFailedGlobal = new AtomicBoolean(false);

    /**
     * [DELTA] 2026-10-19: el `return null` de abajo era MUDO. Costo una sesion entera: D3 culpo al
     * compilador DF cuando en realidad el programa no estaba en {@code PROGRAMS} porque el llamador
     * (el self-test G3c) nunca llamo a {@link #prepare}. Un null silencioso convierte "falta
     * preparar" en "el kernel no sirve". Un aviso one-shot alcanza para que no vuelva a pasar.
     */
    private static final AtomicBoolean missingProgramWarned = new AtomicBoolean(false);

    private static Method mHolderNoiseParams;

    public static final AtomicLong evalCalls = new AtomicLong();
    public static final AtomicLong evalSamples = new AtomicLong();
    private static final AtomicLong debugScratchDumps = new AtomicLong();

    /**
     * [DELTA] (2026-10-30) CONTADORES DE HANDLES NATIVOS (gate de fuga).
     *
     * <p>POR QUE: `leak_probe.ps1` solo ve bytes privados del proceso. Un `cl_mem`, un `cl_kernel`
     * o un `cl_program` sin soltar no aparece ni en CPU ni en heap, y por eso "el heap esta estable"
     * convivia con "priv sube 1,7 MB/s". El censo estatico tampoco sirve: contar sitios de
     * `clCreateBuffer` contra sitios de `clReleaseMemObject` cuenta LINEAS, no handles vivos (la
     * liberacion esta concentrada en `releaseAll`, un sitio que suelta cinco o siete).
     *
     * <p>QUE CUENTA: TODO handle no nulo creado o soltado por esta clase (buffers, kernels y
     * programas). Los que quedan vivos a proposito son tres familias ACOTADAS y conocidas:
     * <ul>
     *   <li>los `ClProgram` de `PROGRAMS` (programa + 2 kernels + 5 buffers por arbol),</li>
     *   <li>la `Arena` por hilo (hasta 32 buffers por rol),</li>
     *   <li>los kernels y scratch por (programa, hilo) de `KERNEL_HILO`/`SCRATCH_HILO`.</li>
     * </ul>
     * O sea: `vivos` NO tiende a 0, pero si DEJA DE SUBIR cuando el mundo deja de crear arboles.
     * Lo que delata una fuga es que crezca con el tiempo con el mismo mundo. (o_-)
     */
    public static final AtomicLong creados = new AtomicLong();
    public static final AtomicLong liberados = new AtomicLong();

    /** Cadencia del aviso de handles en el log (una linea cada 256 evaluaciones). (o_-) */
    private static final AtomicLong avisosSonda = new AtomicLong();

    /**
     * [DELTA] (2026-10-30) Sonda de handles para el censo de fuga.
     *
     * <p>Se publica sola cada 256 evaluaciones con el prefijo `[W-GPU fuga]`, y ademas se puede
     * leer desde fuera (`OrganelliumGpuDfKernels.sonda()`). (o_-)
     */
    public static String sonda() {
        long c = creados.get();
        long l = liberados.get();
        return "handles creados=" + c + " liberados=" + l + " vivos=" + (c - l)
                + " programas=" + PROGRAMS.size();
    }

    /** [DELTA] (2026-10-30) Apunta un handle recien creado (0 = el driver fallo, no cuenta). (o_-) */
    private static long anotarCreado(long handle) {
        if (handle != 0) {
            creados.incrementAndGet();
        }
        return handle;
    }

    /** [DELTA] (2026-10-30) Suelta un buffer y lo apunta; un handle 0 no es un recurso. (o_-) */
    private static long soltar(long buf) {
        if (buf != 0) {
            liberados.incrementAndGet();
            clReleaseMemObject(buf);
        }
        return 0;
    }

    /** [DELTA] (2026-10-30) Suelta un kernel y lo apunta. (o_-) */
    private static long soltarKernel(long kern) {
        if (kern != 0) {
            liberados.incrementAndGet();
            clReleaseKernel(kern);
        }
        return 0;
    }

    /** [DELTA] (2026-10-30) Suelta un programa y lo apunta. (o_-) */
    private static long soltarPrograma(long prog) {
        if (prog != 0) {
            liberados.incrementAndGet();
            clReleaseProgram(prog);
        }
        return 0;
    }

    // [DELTA] (2026-10-26) FASE 0: espera-en-cola vs ejecucion del dispatch compartido
    // (acumulado; `volcar` no puede leerlo porque corre en otro hilo tras el despachador).
    // Se lee SOLO con la cola creada con profiling (si no, los timestamps no existen).
    // Sin esto, "densidad(GPU)=33 ms" mezcla espera y ejecucion y la varianza 38->303
    // no se puede atribuir. Contadores siempre (3 lecturas mas por dispatch).
    public static final AtomicLong dfEsperaNs = new AtomicLong();
    public static final AtomicLong dfGpuNs = new AtomicLong();
    public static final AtomicLong dfEventos = new AtomicLong();
    // [DELTA] (2026-10-24) enqueue vs finish separados (el lock es inocente, el buf/read
    // tambien: si el kern es pared, que diga cual de los dos).
    public static final AtomicLong dfEnqNs = new AtomicLong();
    public static final AtomicLong dfFinNs = new AtomicLong();
    // [DELTA] (2026-10-24) La espera del MONITOR Java (`GPU_LOCK`), invisible para el device.
    public static final AtomicLong dfLockNs = new AtomicLong();
    public static final AtomicLong dfLockEventos = new AtomicLong();
    /**
     * [DELTA] (2026-10-24) COLA SEGUN HILO (cura de `enqfin`): el despachador (ondas de
     * regiones, FastNoise) encola en la cola de fondo; el latido (celdas) en la principal.
     * El `finish` de la celda ya no espera backlog ajeno. Mismo contexto, mismo `GPU_LOCK`
     * (la seguridad ante el driver no cambia), solo cambia DONDE se espera.
     * Kill-switch `organellium.gpu.bgqueue=false` = todo a la principal (default ON).
     */
    static final boolean BG = !"false".equalsIgnoreCase(
            System.getProperty("organellium.gpu.bgqueue", "true"));

    /** [DELTA] (2026-10-24) La cola que toca para ESTE hilo (ver BG). */
    static long cola(OrganelliumGpuDevice dev) {
        // OJO: aqui va `dev.queue()` (la principal) a proposito: el replaceAll con el que se
        // cableo la cura reescribio esta linea como `cola(dev)` y era recursion infinita
        // (medido el 2026-10-24: StackOverflowError en el dispatch).
        if (BG && OrganelliumGpuDispatcher.esHiloFondo()) {
            return dev.bgQueue();
        }
        // [DELTA] (2026-10-26) COLA POR HILO: los productores del corazon comparten una cola
        // in-order y cada `finish` era una barrera global (el lote costaba 3-6x lo suyo). Con
        // `colaHilo()` cada hilo paga solo su backlog. Con el flag apagado devuelve `queue()`.
        return dev.colaHilo();
    }

    /** [DELTA] Resumen del dispatch compartido (para la linea de reparto de la celda). */
    public static String diagnostico() {
        long n = dfEventos.get();
        if (n == 0) {
            return "df=sin-eventos";
        }
        long nl = dfLockEventos.get();
        return "df=n=" + n + " espera=" + (dfEsperaNs.get() / n) / 1000 + "us"
                + " gpu=" + (dfGpuNs.get() / n) / 1000 + "us"
                + " lock=" + (nl == 0 ? "?" : (dfLockNs.get() / nl) / 1000 + "us");
    }

    /**
     * [DELTA] (2026-10-21) PUNTOS POR WORK-ITEM del kernel `df_eval`.
     *
     * <p><b>MEDIDO Y DESCARTADO: 8 es 2,8x PEOR</b> (3,8 s por region frente a 1,35 s con 1).
     * El cuello del arbol grande NO es la latencia de memoria (no hay ILP que ganar): es el
     * CODIGO (1.965 ramas de spline por punto). El default se queda en 1 = el de antes.
     */
    public static final int PUNTOS_POR_HILO =
            Math.max(1, Integer.getInteger("organellium.gpu.puntosPorHilo", 1));

    /** [DELTA] Los work-items que necesita un lote de {@code n} puntos con K por hilo. */
    public static long workItems(int n) {
        return ((long) n + PUNTOS_POR_HILO - 1) / PUNTOS_POR_HILO;
    }

    /** [DELTA] La cabecera del `#define` que el kernel necesita (va delante de la fuente). */
    public static String definePuntos() {
        return "#define PUNTOS_POR_HILO " + PUNTOS_POR_HILO + "\n";
    }

    /**
     * EvalÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Âºa un ÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Â¡rbol compilado. Retorna null si la GPU no estÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Â¡ disponible o falla
     * (el llamador cae al path Java).
     */
    /**
     * Pre-construye programa+kernel+buffers persistentes para un arbol.
     * BLOQUEA (minutos en primer build) ÃƒÂ¢Ã¢â€šÂ¬Ã¢â‚¬Â llamar SOLO desde hilos builder/test,
     * NUNCA desde workers de worldgen.
     */
    private static void compilarAhora(OrganelliumDfClCompiler.Compiled tree) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || buildFailedGlobal.get()) return;
        // [DELTA] (2026-10-22) S2-a: EL BUILD NO TOMA `GPU_LOCK`.
        // POR QUE (medido, pregen radio 8, 3 reps): el build de OpenCL de un filler tarda
        // minutos y se hacia con `GPU_LOCK` en la mano => los 2 hilos del POOL quedaban dentro y
        // el latido, que necesita `evalTree` (mismo lock), no podia producir NADA:
        // `regiones=10 producidas=1-2 sin_lattice=2805` y la tasa -20,6%.
        // Los builds se serializan entre si con `BUILDER` (un hilo), no con el lock de dispatch:
        // crear/compilar un programa NO usa la cola de comandos, asi que no compite con un
        // `clEnqueueNDRangeKernel` en vuelo. (μ_μ)
        // [DELTA] (2026-10-26) Aviso de compilacion REAL (ver AVISO_COMPILA): una vez por arbol.
        boolean nuevo = !PROGRAMS.containsKey(keyOf(tree));
        if (nuevo && AVISO_COMPILA.add(keyOf(tree))) {
            LOGGER.info("[W-GPU dfcl] COMPILANDO arbol (fuente/driver nuevos; el binario se cachea"
                    + " en disco para el proximo arranque). Mientras dure, el mundo va a CPU.");
        }
        getOrBuild(dev, tree);
    }

    /** Un solo hilo para los builds: serializa las compilaciones sin frenar los dispatches. */
    private static final java.util.concurrent.ExecutorService BUILDER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "organellium-dfcl-builder");
                t.setDaemon(true);
                return t;
            });

    /**
     * [DELTA] (2026-10-26) `prepare` NO BLOQUEA. Antes llamaba a `getOrBuild` en el hilo que
     * preguntaba: con la cache de binarios fria, un worker de worldgen se quedaba DENTRO de
     * `clBuildProgram` durante minutos. MEDIDO (agua2, `jstack` + watchdog): server esperando
     * 137 s el chunk (-4,6) en `biomes` con "pool: activos=4 cola=85 completados=283" — cuatro
     * workers activos y nada completaba. Es la misma familia que el cuelgue al 6 %/100 %, pero en
     * el pool en vez de en el server thread.
     *
     * <p>Ahora: si ya esta, vuelve; si no, lo AGENDA en `BUILDER` y vuelve. Los llamadores de
     * `CoralRuidosGpu` ya tratan el "no listo" como fallo y siguen en CPU (`evalTree` devuelve
     * null), asi que el mundo carga y la GPU entra cuando el build termina. (o_O)
     */
    public static void prepare(OrganelliumDfClCompiler.Compiled tree) {
        if (tree == null || listo(tree)) {
            return;
        }
        prepareAsync(tree);
    }

    /** Arboles con build en curso (para no encolar dos veces el mismo). */
    private static final java.util.Set<String> PREPARANDOSE =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** @return true si el programa del arbol ya esta construido (no bloquea). */
    public static boolean listo(OrganelliumDfClCompiler.Compiled tree) {
        return tree != null && PROGRAMS.containsKey(keyOf(tree));
    }

    /**
     * [DELTA] (2026-10-22) S2-a: construye el programa EN SU HILO, sin bloquear a quien llama.
     *
     * <p>Lo llama el productor (hilos del POOL): antes pagaba el build dentro del pool y con
     * `GPU_LOCK`, y eso dejaba al latido sin poder evaluar. Ahora el pool solo encola el build y
     * sigue sirviendo lo que ya esta listo; la region se re-pide en la siguiente ola.
     */
    public static void prepareAsync(OrganelliumDfClCompiler.Compiled tree) {
        if (tree == null || listo(tree)) {
            return;
        }
        final String clave = keyOf(tree);
        if (!PREPARANDOSE.add(clave)) {
            return;
        }
        long t0 = System.nanoTime();
        BUILDER.execute(() -> {
            try {
                compilarAhora(tree);
                LOGGER.info("[W-GPU dfcl] S2-a: build ASINCRONO de {} en {} ms",
                        clave, (System.nanoTime() - t0) / 1_000_000L);
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU dfcl] S2-a: build asincrono fallo ({}): {}",
                        clave, t.toString());
            } finally {
                PREPARANDOSE.remove(clave);
            }
        });
    }

    public static double[] evalTree(OrganelliumDfClCompiler.Compiled tree,
                                    int[] xs, int[] ys, int[] zs) {
        return evalTree(tree, xs, ys, zs, 0, 0, 4, 0);
    }

    /**
     * WG-D: evalua multiples lotes de coordenadas (uno por chunk) en UNA llamada
     * de kernel. La expectativa es amortizar overhead de dispatch y reducir
     * contention GPU-render cuando varios chunks piden tablas al mismo tiempo.
     *
     * <p>Contrato: todos los lotes DEBEN provenir del mismo {@code tree} (mismo
     * arbol compilado). Si longitudes son heterogeneas, concatenamos internamente
     * con offsets; los resultados se devuelven en orden, cada uno con su longitud.
     *
     * @return lista de double[] con el mismo numero de entradas y orden que {@code batch}.
     *         Devuelve null si GPU no disponible o falla.
     */
    public static java.util.List<double[]> evalTreeBatch(
            OrganelliumDfClCompiler.Compiled tree,
            java.util.List<int[]> xsBatch,
            java.util.List<int[]> ysBatch,
            java.util.List<int[]> zsBatch,
            java.util.List<int[]> gridBatch) {
        // [DELTA] FLANCO 2: un solo consumidor de la GPU => la prioridad no se puede saltar.
        return OrganelliumGpuDispatcher.ejecutar(OrganelliumGpuDispatcher.prioridadActual(),
                () -> evalTreeBatchDirecto(tree, xsBatch, ysBatch, zsBatch, gridBatch));
    }

    static java.util.List<double[]> evalTreeBatchDirecto(
            OrganelliumDfClCompiler.Compiled tree,
            java.util.List<int[]> xsBatch,
            java.util.List<int[]> ysBatch,
            java.util.List<int[]> zsBatch,
            java.util.List<int[]> gridBatch) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || buildFailedGlobal.get()) return null;
        if (xsBatch.isEmpty()) return java.util.Collections.emptyList();
        synchronized (candado()) {
            ClProgram cp = PROGRAMS.get(keyOf(tree));
            if (cp == null) return null;
            return dispatchBatch(dev, cp, tree, xsBatch, ysBatch, zsBatch, gridBatch);
        }
    }

    /**
     * Variante con parametros del grid de columnas (solo necesarios si
     * tree.columnSlots > 0): origen del grid de columnas en bloques, ancho de
     * celda y la Y de la primera esquina (first-Y-wins de Cache2D).
     */
    public static double[] evalTree(OrganelliumDfClCompiler.Compiled tree,
                                    int[] xs, int[] ys, int[] zs,
                                    int gridBaseX, int gridBaseZ, int cellW, int colY) {
        // [DELTA] (2026-10-22) TODO dispatch pasa por el DESPACHADOR UNICO (prioridad real).
        int prio = OrganelliumGpuDispatcher.prioridadActual();
        return OrganelliumGpuDispatcher.ejecutar(prio,
                () -> evalTreeDirecto(tree, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY));
    }

    static double[] evalTreeDirecto(OrganelliumDfClCompiler.Compiled tree,
                                    int[] xs, int[] ys, int[] zs,
                                    int gridBaseX, int gridBaseZ, int cellW, int colY) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || buildFailedGlobal.get()) return null;
        // Serializacion total del dispatch: los workers de worldgen llegan aqui
        // concurrentes y el driver NVIDIA no perdona uso concurrente/eviction.
        synchronized (candado()) {
            ClProgram cp = PROGRAMS.get(keyOf(tree));
            // FIX colapso worldgen: lookup NO-bloqueante. El build sincrono bajo
            // este lock congelaba TODOS los workers minutos (spawn-chunks-only bug).
            if (cp == null) {
                if (missingProgramWarned.compareAndSet(false, true)) {
                    LOGGER.warn("[W-GPU dfcl] evalTree SIN programa preparado (Ãƒâ€šÃ‚Â¿falta prepare()?): "
                            + "se devuelve null y el llamador cae a CPU. key={}", keyOf(tree));
                }
                return null;
            }
            return dispatch(dev, cp, tree, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY);
        }
    }

    /** Registro por fuente: programa + kernel handle + buffers estaticos persistentes. */
    public record ClProgram(long program, long kernel, long colKernel,
                             long bufP, long bufO, long bufA, long bufL,
                             long bufScratch, int columnSlots) {

        /**
         * [DELTA] (2026-10-26) El `df_eval` de ESTE hilo.
         *
         * <p>POR QUE: los argumentos de un kernel viven en el OBJETO kernel, no en la llamada. Hoy
         * hay UN `cl_kernel` por programa, compartido: por eso todo el camino va bajo `GPU_LOCK`
         * (si no, dos hilos se pisan los args). Con `colaHilo` encendido se crea uno por
         * (programa, hilo) — el programa compilado se comparte, el objeto kernel es barato — y el
         * candado deja de ser necesario. Con el flag apagado devuelve el de siempre.
         */
        public long kernelT() {
            return OrganelliumGpuDevice.COLA_HILO
                    ? kernelsDeHilo(this)[0] : kernel;
        }

        /** [DELTA] (2026-10-26) El `col_fill` de ESTE hilo (ver `kernelT`). */
        public long colKernelT() {
            return OrganelliumGpuDevice.COLA_HILO
                    ? kernelsDeHilo(this)[1] : colKernel;
        }
    }

    /**
     * [DELTA] (2026-10-26, ADR 0017) Aviso de COMPILACION (una vez por arbol). Los binarios se
     * cachean en disco (`run/build/organellium-cl-cache`), asi que esto deberia salir UNA vez por
     * fuente/driver nuevo y nunca mas. Cuando sale, el mundo va a CPU mientras compila: es un
     * sintoma que hay que VER, no adivinar. (•_•)
     */
    private static final java.util.Set<String> AVISO_COMPILA =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final java.util.concurrent.ConcurrentHashMap<String, ClProgram> PROGRAMS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * [DELTA] (2026-10-26) SCRATCH DE COLUMNA POR HILO.
     *
     * <p>POR QUE: `col_fill` ESCRIBE el scratch y `df_eval` lo lee. Con UNA cola el driver los
     * serializa y el buffer del programa es correcto; con `colaHilo` dos hilos pueden tener un
     * `col_fill` en vuelo a la vez sobre el MISMO buffer => el segundo lee la columna del primero
     * => terreno distinto segun el hilo, NO determinista (el criterio del proyecto mas caro de
     * romper). Por eso el scratch deja de ser del programa y pasa a ser de (programa, hilo).
     *
     * <p>Tamano: `columnSlots * 25` doubles por hilo (centinela -7777 = "col_fill no escribio").
     * Se crea una vez por par y se reutiliza; si el buffer no se puede crear se cae al del
     * programa (correcto mientras el flag de cola por hilo este apagado).
     */
    private static final java.util.concurrent.ConcurrentHashMap<Long,
            java.util.concurrent.ConcurrentHashMap<Thread, Long>> SCRATCH_HILO =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** [DELTA] (2026-10-26) Avisos del lote de celda (senal de tratamiento en los A/B). */
    private static final java.util.concurrent.atomic.AtomicLong N_LOTES =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-10-26) EL CANDADO DEL CAMINO CALIENTE.
     *
     * <p>CON el modelo encendido devuelve un objeto POR HILO: no hay contencion, porque ya no hay
     * estado compartido (cola, kernels, scratch, arena y buffers de lote son del hilo; los buffers
     * estaticos del arbol son READ-ONLY). SIN el modelo devuelve `GPU_LOCK`, o sea el
     * comportamiento de siempre, bit a bit.
     */
    private static final ThreadLocal<Object> CANDADO_HILO = ThreadLocal.withInitial(Object::new);

    static Object candado() {
        return OrganelliumGpuDevice.COLA_HILO ? CANDADO_HILO.get() : GPU_LOCK;
    }

    /**
     * [DELTA] (2026-10-26) Kernels `df_eval` y `col_fill` por (programa, hilo).
     *
     * <p>Se crean una vez por par y se reutilizan. Las entradas de hilos muertos se podan al pedir
     * (cada mundo lanza sus rondas del corazon), igual que las colas en `OrganelliumGpuDevice`.
     */
    private static final java.util.concurrent.ConcurrentHashMap<Long,
            java.util.concurrent.ConcurrentHashMap<Thread, long[]>> KERNEL_HILO =
            new java.util.concurrent.ConcurrentHashMap<>();

    static long[] kernelsDeHilo(ClProgram cp) {
        var porHilo = KERNEL_HILO.computeIfAbsent(cp.program(),
                k -> new java.util.concurrent.ConcurrentHashMap<>());
        Thread yo = Thread.currentThread();
        // [DELTA] (2026-10-30) LA PODA VA ANTES DEL ATAJO. Antes solo se podaba cuando el hilo
        // actual NO tenia entrada, o sea que el caso normal (hilo caliente, que ya la tiene) era
        // justo el que nunca podaba: cada hilo muerto dejaba su kernel Y su `Thread` clavados en el
        // mapa para siempre (el mapa lo retiene en fuerte). (x_x)
        podarKernelsMuertos(porHilo, cp);
        long[] ya = porHilo.get(yo);
        if (ya != null) {
            return ya;
        }
        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        // Los programas por FUENTE (reglas de superficie: `buildProgramFromSource`) no tienen
        // `df_eval`/`col_fill`: se marcan con `colKernel == 0` y su kernel es otro. Si se pidiera
        // `df_eval` ahi, `clCreateKernel` fallaria y el camino caeria al handle COMPARTIDO (carrera
        // de argumentos, que es justo lo que esto elimina).
        boolean superficie = cp.colKernel() == 0;
        String nombre = superficie ? "evaluate_surface_rules" : "df_eval";
        long k = anotarCreado(clCreateKernel(cp.program(), nombre, kErr));
        if (k == 0 || kErr.get(0) != CL_SUCCESS) {
            // OJO: aqui van los handles CRUDOS del programa, no `kernelT()` (seria recursion).
            long[] compartido = new long[]{cp.kernel(), cp.colKernel()};
            porHilo.putIfAbsent(yo, compartido);   // cacheado para no reintentar en cada lote
            return compartido;
        }
        long ck = 0;
        if (!superficie) {
            ck = anotarCreado(clCreateKernel(cp.program(), "col_fill", kErr));
            if (ck == 0 || kErr.get(0) != CL_SUCCESS) {
                soltarKernel(k);
                long[] compartido = new long[]{cp.kernel(), cp.colKernel()};
                porHilo.putIfAbsent(yo, compartido);
                return compartido;
            }
        }
        long[] nuevo = new long[]{k, ck};
        long[] antes = porHilo.putIfAbsent(yo, nuevo);
        if (antes != null) {
            soltarKernel(k);
            soltarKernel(ck);
            return antes;
        }
        return nuevo;
    }

    private static long scratchDeHilo(OrganelliumGpuDevice dev, ClProgram cp, boolean fp32) {
        if (!OrganelliumGpuDevice.COLA_HILO) {
            return cp.bufScratch();
        }
        var porHilo = SCRATCH_HILO.computeIfAbsent(cp.program(),
                k -> new java.util.concurrent.ConcurrentHashMap<>());
        Thread yo = Thread.currentThread();
        // [DELTA] (2026-10-30) Aqui NO habia poda de ninguna clase (ver `podarScratchMuertos`). (x_x)
        podarScratchMuertos(porHilo, cp);
        Long ya = porHilo.get(yo);
        if (ya != null) {
            return ya;
        }
        int slots = Math.max(1, cp.columnSlots());
        double[] sentinel = new double[slots * 25];
        java.util.Arrays.fill(sentinel, -7777.0);
        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long b = anotarCreado(clCreateBuffer(dev.context(),
                (long) CL_MEM_READ_WRITE | (long) CL_MEM_COPY_HOST_PTR,
                toParamBuffer(sentinel, fp32), bErr));
        if (b == 0 || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU dfcl] scratch de hilo fallo (err={}): se usa el del programa",
                    bErr.get(0));
            return cp.bufScratch();
        }
        Long antes = porHilo.putIfAbsent(yo, b);
        if (antes != null) {
            soltar(b);
            return antes;
        }
        return b;
    }

    /**
     * [DELTA] (2026-10-30) Suelta los kernels por hilo de los hilos que ya murieron.
     *
     * <p>OJO (bug latente que este arreglo destapa): cuando `clCreateKernel` falla, la entrada
     * guarda los handles CRUDOS del PROGRAMA (`cp.kernel()` / `cp.colKernel()`), que no son de este
     * hilo y siguen vivos en `PROGRAMS`. Soltarlos aqui dejaria el programa con un kernel liberado y
     * el dispatch siguiente usaria un handle muerto. Por eso se comparan antes de soltar. (o_-)
     */
    private static void podarKernelsMuertos(
            java.util.concurrent.ConcurrentHashMap<Thread, long[]> porHilo, ClProgram cp) {
        if (porHilo.size() < 2) {
            return;
        }
        for (var e : porHilo.entrySet()) {
            Thread t = e.getKey();
            if (t.isAlive() || !porHilo.remove(t, e.getValue())) {
                continue;
            }
            long[] k = e.getValue();
            if (k[0] != 0 && k[0] != cp.kernel()) {
                soltarKernel(k[0]);
            }
            if (k[1] != 0 && k[1] != cp.colKernel()) {
                soltarKernel(k[1]);
            }
        }
    }

    /**
     * [DELTA] (2026-10-30) Suelta el scratch de columnas de los hilos muertos.
     *
     * <p>ESTA ERA LA FUGA GRANDE DE L41: `SCRATCH_HILO` no podaba NADA. Cada hilo que moria dejaba
     * su `cl_mem` (y su `Thread`, que el mapa retiene en fuerte) para siempre. El scratch mide
     * `columnSlots * 25` doubles: en los arboles con cache de columna son cientos de KB por hilo
     * muerto, y el corazon lanza rondas nuevas por mundo. La guarda contra `cp.bufScratch()` es la
     * misma de `podarKernelsMuertos`: el buffer del PROGRAMA no es de este hilo. (x_x)
     */
    private static void podarScratchMuertos(
            java.util.concurrent.ConcurrentHashMap<Thread, Long> porHilo, ClProgram cp) {
        if (porHilo.size() < 2) {
            return;
        }
        for (var e : porHilo.entrySet()) {
            Thread t = e.getKey();
            if (t.isAlive() || !porHilo.remove(t, e.getValue())) {
                continue;
            }
            long b = e.getValue();
            if (b != 0 && b != cp.bufScratch()) {
                soltar(b);
            }
        }
    }

    /**
     * Clave del registro runtime. NO basta el fuente: arboles distintos pueden
     * compartir texto identico con parametros distintos viviendo en los buffers
     * (colision BlendedNoise[overworld] vs [alt] - leccion regla 14).
     */
    /**
     * Clave pÃƒÆ’Ã‚Âºblica para uso externo (CornerCache speculative cache).
     */
    public static String keyOf(OrganelliumDfClCompiler.Compiled t) {
        // [DELTA] (2026-10-23) LA CLAVE SE CALCULA UNA VEZ POR ARBOL, no en cada dispatch.
        // POR QUE: `Arrays.hashCode` recorre TODOS los arrays de hojas (perms/oxys/amps/leafParams)
        // y esta funcion se llama en CADA `evalTree` (acuifero, medula, reglas). Cachearlo por
        // identidad es exacto: el contenido de un `Compiled` no cambia despues de compilarse.
        // (La clave sigue siendo de CONTENIDO para que dos arboles identicos compartan programa.) (⌒‿⌒)
        String ya = CLAVES.get(t);
        if (ya != null) {
            return ya;
        }
        long h = t.kernelSource.hashCode();
        h = h * 31 + java.util.Arrays.hashCode(t.perms);
        h = h * 31 + java.util.Arrays.hashCode(t.oxys);
        h = h * 31 + java.util.Arrays.hashCode(t.amps);
        h = h * 31 + java.util.Arrays.hashCode(t.leafParams);
        String clave = t.kernelSource.length() + '-' + Long.toHexString(h);
        CLAVES.put(t, clave);
        return clave;
    }

    /** [DELTA] Las claves ya calculadas (por identidad del arbol compilado). */
    private static final java.util.Map<OrganelliumDfClCompiler.Compiled, String> CLAVES =
            java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());

    private static ClProgram getOrBuild(OrganelliumGpuDevice dev, OrganelliumDfClCompiler.Compiled tree) {
        ClProgram hit = PROGRAMS.get(keyOf(tree));
        if (hit != null) return hit;
        if (buildFailedGlobal.get()) return null;
        // [DELTA] (2026-10-26) Con el modelo encendido el candado del camino caliente es POR HILO,
        // asi que dos hilos pueden llegar aqui a la vez con la misma clave. El registro se
        // serializa en `PROGRAMS` para no compilar dos veces el mismo arbol (y no filtrar buffers).
        synchronized (PROGRAMS) {
            return getOrBuildSerializado(dev, tree);
        }
    }

    private static ClProgram getOrBuildSerializado(OrganelliumGpuDevice dev,
                                                   OrganelliumDfClCompiler.Compiled tree) {
        ClProgram otra = PROGRAMS.get(keyOf(tree));
        if (otra != null) return otra;
        if (buildFailedGlobal.get()) return null;

        long program = clProgramFromSourceOrDisk(dev, tree.kernelSource, tree.fp32);
        if (program == 0) return null;

        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = anotarCreado(clCreateKernel(program, "df_eval", kErr));
        if (kern == 0 || kErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU dfcl] createKernel fallo (err={})", kErr.get(0));
            // [DELTA] (2026-10-30) FUGA: el programa ya estaba compilado y no lo registraba nadie
            // (`PROGRAMS.put` es al final) => quedaba vivo para siempre, y cada reintento del build
            // dejaba otro. Se suelta aqui. (x_x)
            soltarKernel(kern);
            soltarPrograma(program);
            return null;
        }
        long colKern = anotarCreado(clCreateKernel(program, "col_fill", kErr));
        if (colKern == 0 || kErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU dfcl] createKernel col_fill fallo (err={})", kErr.get(0));
            soltarKernel(kern);
            soltarKernel(colKern);
            soltarPrograma(program);   // [DELTA] (2026-10-30) el programa tampoco era de nadie (x_x)
            return null;
        }

        // Buffers ESTATICOS del arbol: suben UNA vez, viven hasta el fin del JVM.
        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long bufP = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                BufferUtils.createByteBuffer(Math.max(256, tree.perms.length)).put(tree.perms).flip(), bErr));
        long bufO = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                toParamBuffer(tree.oxys, tree.fp32), bErr));
        long bufA = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                toParamBuffer(tree.amps, tree.fp32), bErr));
        long bufL = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR,
                toParamBuffer(tree.leafParams, tree.fp32), bErr));
        // Scratch de caches de columna: nSlots*25 doubles (contenido reescrito
        // por col_fill en cada dispatch; el buffer persiste). Centinela -7777:
        // si una lectura lo devuelve, col_fill no escribio esa celda.
        int slots = Math.max(1, tree.columnSlots);
        double[] sentinel = new double[slots * 25];
        java.util.Arrays.fill(sentinel, -7777.0);
        long bufScratch = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_WRITE | (long) CL_MEM_COPY_HOST_PTR,
                toParamBuffer(sentinel, tree.fp32), bErr));
        if (bufP == 0 || bufO == 0 || bufA == 0 || bufL == 0 || bufScratch == 0
                || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU dfcl] buffers estaticos fallo (err={})", bErr.get(0));
            releaseAll(bufP, bufO, bufA, bufL, bufScratch);
            soltarKernel(kern);
            soltarKernel(colKern);
            soltarPrograma(program);   // [DELTA] (2026-10-30) idem: sin esto el programa fugaba (x_x)
            return null;
        }

        ClProgram cp = new ClProgram(program, kern, colKern, bufP, bufO, bufA, bufL,
                bufScratch, tree.columnSlots);
        PROGRAMS.put(keyOf(tree), cp);
        return cp;
    }

    /**
     * Build an OpenCL program from source code.
     * Returns a ClProgram with null buffers (for surface rules that manage their own buffers).
     */
    public static ClProgram buildProgramFromSource(String source) {
        return OrganelliumGpuDispatcher.ejecutar(OrganelliumGpuDispatcher.PRIO_RESTO,
                () -> buildProgramFromSourceDirecto(source));
    }

    static ClProgram buildProgramFromSourceDirecto(String source) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || buildFailedGlobal.get()) return null;
        
        synchronized (candado()) {
            // [DELTA] (2026-10-26) Sin `Compiled` a la vista (reglas de surface por fuente suelta):
            // camino HEREDADO (arbolFp32=false) => mismo binario y misma clave de cache de siempre.
            long program = clProgramFromSourceOrDisk(dev, source, false);
            if (program == 0) return null;
            
            IntBuffer kErr = BufferUtils.createIntBuffer(1);
            long kern = anotarCreado(clCreateKernel(program, "evaluate_surface_rules", kErr));
            if (kern == 0 || kErr.get(0) != CL_SUCCESS) {
                LOGGER.warn("[W-GPU surface] createKernel fallo (err={})", kErr.get(0));
                // [DELTA] (2026-10-30) FUGA: el programa compilado no lo registraba nadie (esta via
                // no pasa por `PROGRAMS`), asi que un fallo de `clCreateKernel` lo dejaba vivo para
                // siempre. (x_x)
                soltarKernel(kern);
                soltarPrograma(program);
                return null;
            }
            
            // Return with null buffers - surface rules manage their own
            return new ClProgram(program, kern, 0, 0, 0, 0, 0, 0, 0);
        }
    }

    /**
     * [DELTA] (2026-10-26) FASE 1a: VIA DIRECTA (mismo `dispatch`, sin despachador).
     *
     * <p>POR QUE: el despachador es una cola Java con prioridades SIN desalojo: una onda larga
     * ajena (FastNoise) bloquea al coral cientos de ms (varianza 38-&gt;303 del batch). La via
     * directa encola en la misma cola in-order bajo el mismo `GPU_LOCK` (misma seguridad ante
     * el driver) pero sin la espera de cola Java: la planificacion la hace el hardware.
     * Los valores son BIT-IDENTICOS (mismo kernel, mismos inputs: lo prueba T1'').
     *
     * <p>RIESGO DOCUMENTADO: sin el timeout del despachador, un driver colgado cuelga ESTE
     * hilo. En el latido eso es degradacion (vanilla en todas partes, la CPU nunca espera),
     * no cuelgue del juego. El -36 se detecta en el encolado y cae a CPU igual que antes.
     */
    public static double[] evalDirecto(OrganelliumDfClCompiler.Compiled tree,
                                       int[] xs, int[] ys, int[] zs,
                                       int gridBaseX, int gridBaseZ, int cellW, int colY) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || buildFailedGlobal.get()) {
            return null;
        }
        long tLock0 = System.nanoTime();
        synchronized (candado()) {
            dfLockNs.addAndGet(System.nanoTime() - tLock0);
            dfLockEventos.incrementAndGet();
            ClProgram cp = PROGRAMS.get(keyOf(tree));
            if (cp == null) {
                return null;
            }
            return dispatch(dev, cp, tree, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY);
        }
    }

    // [DELTA] (2026-10-24) Splits de pared del dispatch (el lock es inocente: 0,25 ms).
    // Si el batch tarda 100 ms con 2 ms de device, estan aqui: subidas del driver,
    // kernel+finish, o readback. Contadores + aviso con n y MB (el memo puede ser de MB).
    public static final AtomicLong dfBufNs = new AtomicLong();
    public static final AtomicLong dfKernNs = new AtomicLong();
    public static final AtomicLong dfReadNs = new AtomicLong();
    private static final AtomicLong dfSlowAvisos = new AtomicLong();
    private static final AtomicLong dfDespachos = new AtomicLong();

    private static double[] dispatch(OrganelliumGpuDevice dev, ClProgram cp,
                                     OrganelliumDfClCompiler.Compiled tree,
                                     int[] xs, int[] ys, int[] zs,
                                     int gridBaseX, int gridBaseZ, int cellW, int colY) {
        int n = xs.length;
        long tBuf0 = System.nanoTime();
        IntBuffer bErr = BufferUtils.createIntBuffer(1);

        ByteBuffer xBuf = BufferUtils.createByteBuffer(n * 4);
        ByteBuffer yBuf = BufferUtils.createByteBuffer(n * 4);
        ByteBuffer zBuf = BufferUtils.createByteBuffer(n * 4);
        xBuf.asIntBuffer().put(xs);
        yBuf.asIntBuffer().put(ys);
        zBuf.asIntBuffer().put(zs);

        long bufX = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, xBuf, bErr));
        long bufY = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, yBuf, bErr));
        long bufZ = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, zBuf, bErr));
        long bufOut = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY,
                (long) n * outputElementBytes(tree.fp32), bErr));
        // [DELTA] (2026-10-22) E4: el scratch de la MEMOIZACION por punto (memoSlots valores por
        // punto). Es un __global mas, como leafParams: una funcion C no ve el array del kernel.
        long bufMemo = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_WRITE,
                memoBytes(tree, n), bErr));
        if (bufX == 0 || bufY == 0 || bufZ == 0 || bufOut == 0 || bufMemo == 0
                || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU dfcl] createBuffer dinamico fallo (err={})", bErr.get(0));
            releaseAll(bufX, bufY, bufZ, bufOut, bufMemo);
            return null;
        }

        long kern = cp.kernelT();
        // [DELTA] (2026-10-26) El scratch de columna es POR HILO (ver `scratchDeHilo`).
        final long scratch = cp.columnSlots() > 0
                ? scratchDeHilo(dev, cp, tree.fp32) : cp.bufScratch();
        long msBuf = (System.nanoTime() - tBuf0) / 1_000_000L;
        dfBufNs.addAndGet(System.nanoTime() - tBuf0);
        try {
            // PASADA 1: col_fill (solo si el arbol tiene caches de columna).
            // La cola es in-order => df_eval ve el scratch lleno.
            if (cp.columnSlots() > 0) {
                IntBuffer metaBuf = BufferUtils.createIntBuffer(5)
                        .put(gridBaseX).put(gridBaseZ).put(cellW).put(colY)
                        .put(cp.columnSlots()).flip();
                long bufMeta = anotarCreado(clCreateBuffer(dev.context(),
                        (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, metaBuf, bErr));
                if (bufMeta == 0) {
                    // [DELTA] (2026-10-30) DOBLE FALLO DE ESTE `if`: (a) soltaba x,y,z y salida
                    // AQUI y el `finally` del metodo las volvia a soltar (doble free); (b) NO
                    // soltaba `bufMemo`, el scratch de memoizacion creado unas lineas antes, que
                    // puede ser de MB. Ahora solo se hace `return null`: el `finally` del metodo es
                    // el unico dueno de x,y,z,salida y memo. (x_x)
                    return null;
                }
                try {
                    clSetKernelArg1p(cp.colKernelT(), 0, scratch);
                    clSetKernelArg1p(cp.colKernelT(), 1, bufMeta);
                    clSetKernelArg1p(cp.colKernelT(), 2, cp.bufP());
                    clSetKernelArg1p(cp.colKernelT(), 3, cp.bufO());
                    clSetKernelArg1p(cp.colKernelT(), 4, cp.bufA());
                    clSetKernelArg1p(cp.colKernelT(), 5, cp.bufL());
                    PointerBuffer gwsCol = memCallocPointer(1);
                    gwsCol.put(0, 32); // 25 columnas redondeadas
                    try {
                        check(clEnqueueNDRangeKernel(cola(dev), cp.colKernelT(), 1,
                                (PointerBuffer) null, gwsCol, (PointerBuffer) null,
                                (PointerBuffer) null, (PointerBuffer) null), "col NDRange");
                    } finally {
                        // [DELTA] (2026-10-30) `gwsCol` es memoria NATIVA: se libera tambien si el
                        // encolado lanza (antes quedaban 16 B por fallo). (o_-)
                        memFree(gwsCol);
                    }
                } finally {
                    soltar(bufMeta);
                }
            }

            clSetKernelArg1p(kern, 0, bufX);
            clSetKernelArg1p(kern, 1, bufY);
            clSetKernelArg1p(kern, 2, bufZ);
            clSetKernelArg1p(kern, 3, cp.bufP());
            clSetKernelArg1p(kern, 4, cp.bufO());
            clSetKernelArg1p(kern, 5, cp.bufA());
            clSetKernelArg1p(kern, 6, cp.bufL());
            clSetKernelArg1p(kern, 7, scratch);
            clSetKernelArg1i(kern, 8, gridBaseX);
            clSetKernelArg1i(kern, 9, gridBaseZ);
            clSetKernelArg1i(kern, 10, cellW);
            clSetKernelArg1p(kern, 11, bufOut);
            clSetKernelArg1i(kern, 12, n);
            clSetKernelArg1p(kern, 13, bufMemo);

            PointerBuffer gws = memCallocPointer(1);
            // [DELTA] PUNTOS_POR_HILO puntos por work-item => un work-item por cada K puntos.
        gws.put(0, nextPow2((int) Math.min(Integer.MAX_VALUE, workItems(n))));
            // [DELTA] (2026-10-26) FASE 0: evento para espera-vs-ejecucion (solo con profiling;
            // apagado es un null y no cambia nada). Se lee aqui mismo porque este dispatch corre
            // en el hilo del despachador (el ThreadLocal de `volcar` no lo veria).
            PointerBuffer evDf = GpuPerfil.ACTIVO ? memCallocPointer(1) : null;
            long tKern0 = System.nanoTime();
            try {
                check(clEnqueueNDRangeKernel(cola(dev), kern, 1, (PointerBuffer) null,
                        gws, (PointerBuffer) null, (PointerBuffer) null, evDf), "NDRange");
            } catch (RuntimeException | Error e) {
                // [DELTA] (2026-10-30) `gws` y `evDf` son memoria NATIVA de LWJGL. Antes, si el
                // encolado lanzaba (el -36 del driver), el `memFree` de abajo no se ejecutaba y se
                // perdian 32 B por fallo; con una rafaga de -36 eso no tiene techo. (o_-)
                if (evDf != null) memFree(evDf);
                throw e;
            } finally {
                memFree(gws);
            }
            long tFin0 = System.nanoTime();
            long msEnq = (tFin0 - tKern0) / 1_000_000L;
            // [DELTA] (2026-10-28) EL `clFinish` ES REDUNDANTE: justo debajo hay una lectura
            // BLOQUEANTE sobre la MISMA cola in-order, que ya garantiza que el kernel termino.
            // Medido con la sonda `dispatch LENTO` de esta misma clase: `buf=0 enq=0 fin=49-120ms
            // read=0` -> el peaje era el drenaje, no el computo. Se paga ~3,5 veces por celda
            // (una por lote de densidad). `organellium.gpu.df.finish=true` vuelve al camino viejo
            // para el A/B. (x_x)
            if (DF_FINISH) {
                long tF = System.nanoTime();
                check(clFinish(cola(dev)), "finish");
                GpuPeajes.finish(tF);
            }
            long finNs = System.nanoTime() - tFin0;
            long msKern = (System.nanoTime() - tKern0) / 1_000_000L;
            dfEnqNs.addAndGet(tFin0 - tKern0);
            dfFinNs.addAndGet(finNs);
            dfKernNs.addAndGet(System.nanoTime() - tKern0);
            if (evDf != null) {
                try {
                    long[] t = GpuPerfil.tiempos(evDf.get(0));
                    if (t[0] >= 0 && t[1] >= 0 && t[2] >= 0) {
                        dfEsperaNs.addAndGet(t[1] - t[0]);
                        dfGpuNs.addAndGet(t[2] - t[1]);
                        dfEventos.incrementAndGet();
                    }
                } finally {
                    // [DELTA] (2026-10-30) El `cl_event` tambien es un handle: si la lectura de
                    // tiempos lanzaba, el `clReleaseEvent` (que estaba DENTRO del try) no corria y
                    // el evento quedaba vivo. Ahora se suelta siempre, antes del `memFree`. (o_-)
                    org.lwjgl.opencl.CL10.clReleaseEvent(evDf.get(0));
                    memFree(evDf);
                }
            }
            // DEBUG colcache: primeras 3 tablas con slots -> volcar scratch al host.
            if (cp.columnSlots() > 0 && debugScratchDumps.getAndIncrement() < 3) {
                ByteBuffer sBuf = BufferUtils.createByteBuffer(cp.columnSlots() * 25 * 8);
                check(clEnqueueReadBuffer(cola(dev), scratch, true, 0, sBuf,
                        (PointerBuffer) null, (PointerBuffer) null), "scratch read");
                DoubleBuffer sf = sBuf.asDoubleBuffer();
                StringBuilder sb2 = new StringBuilder("[W-GPU dfcl] scratch dump: ");
                for (int i = 0; i < Math.min(13, cp.columnSlots() * 25); i++) {
                    sb2.append(String.format("%.3f ", sf.get(i)));
                }
                LOGGER.warn(sb2.toString());
            }
            ByteBuffer outBuf = allocOutput(n, tree.fp32);
            long tRead0 = System.nanoTime();
            check(clEnqueueReadBuffer(cola(dev), bufOut, true, 0, outBuf,
                    (PointerBuffer) null, (PointerBuffer) null), "read");
            long msRead = (System.nanoTime() - tRead0) / 1_000_000L;
            dfReadNs.addAndGet(System.nanoTime() - tRead0);
            double[] result = readOutput(outBuf, n, tree.fp32);
            if (msBuf + msKern + msRead >= 40 && dfSlowAvisos.incrementAndGet() <= 8) {
                double memoMb = memoBytes(tree, n) / 1048576.0;
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU dfcl] dispatch LENTO: n={} memoSlots={} memo={}MB"
                                + " buf={}ms enq={}ms fin={}ms read={}ms"
                                + " (medias: buf={}ms kern={}ms read={}ms)",
                        n, tree.memoSlots, String.format("%.1f", memoMb), msBuf, msEnq,
                        finNs / 1_000_000L, msRead,
                        dfBufNs.get() / Math.max(1, dfDespachos.get()) / 1_000_000L,
                        dfKernNs.get() / Math.max(1, dfDespachos.get()) / 1_000_000L,
                        dfReadNs.get() / Math.max(1, dfDespachos.get()) / 1_000_000L);
            }
            dfDespachos.incrementAndGet();

            evalCalls.incrementAndGet();
            evalSamples.addAndGet(n);
            return result;
        } catch (Throwable t) {
            // Recuperacion err=-36: la queue muere tras builds gigantes (driver NVIDIA).
            if (t.toString().contains("-36") && dev.recreateQueueIfBroken()) {
                LOGGER.warn("[W-GPU dfcl] queue recreada - reintento de dispatch");
                return dispatch(dev, cp, tree, xs, ys, zs,
                        gridBaseX, gridBaseZ, cellW, colY); // un solo reintento
            }
            LOGGER.warn("[W-GPU dfcl] evaluacion fallo (fallback Java): {}",
                    t.toString(), t);
            return null;
        } finally {
            releaseAll(bufX, bufY, bufZ, bufOut);
            soltar(bufMemo);
            // [DELTA] (2026-10-30) Sonda de handles cada 256 dispatches, DESPUES de soltar: es la
            // linea con la que la proxima corrida puede afirmar si `vivos` se queda quieto (bien) o
            // sube con el mundo (fuga). Sin ella, "el heap esta estable" era todo lo que sabiamos. (o_-)
            if ((avisosSonda.incrementAndGet() & 255L) == 0L) {
                LOGGER.info("[W-GPU fuga] {}", sonda());
            }
        }
    }

    /**
     * [DELTA] (2026-10-22) LA ONDA: N arboles con las MISMAS coordenadas en UNA pasada.
     *
     * <p>POR QUE (la otra mitad del punto 2): `dispatch` hace upload + kernel + <b>clFinish</b> por
     * arbol, o sea que los 5 fillers de una celda se ejecutan EN SERIE con cinco esperas. Aqui las
     * coordenadas se suben UNA vez, se encolan los N kernels (la cola es in-order: no hace falta
     * sincronizar entre ellos) y se hace <b>UN</b> `clFinish` al final. Los buffers viven dentro de
     * esta llamada y se liberan aqui: no hay ciclo de vida que se pueda romper (fue el fallo de
     * S2-b, donde los buffers sobrevivian a la cola). (￣▽￣)
     *
     * <p>Requiere {@code columnSlots == 0} (los fillers del coral): el col_fill es por lote y no se
     * puede compartir entre arboles. Si alguno lo pide, devuelve {@code null} y el llamador usa el
     * camino de uno en uno.
     *
     * @return un double[] por arbol, en el mismo orden; {@code null} si no se puede
     */
    public static java.util.List<double[]> evalTreesMany(
            java.util.List<OrganelliumDfClCompiler.Compiled> trees,
            int[] xs, int[] ys, int[] zs,
            int gridBaseX, int gridBaseZ, int cellW, int colY) {
        int prio = OrganelliumGpuDispatcher.prioridadActual();
        return OrganelliumGpuDispatcher.ejecutar(prio,
                () -> evalTreesManyDirecto(trees, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY));
    }

    static java.util.List<double[]> evalTreesManyDirecto(
            java.util.List<OrganelliumDfClCompiler.Compiled> trees,
            int[] xs, int[] ys, int[] zs,
            int gridBaseX, int gridBaseZ, int cellW, int colY) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (trees == null || trees.isEmpty() || !dev.isAvailable() || buildFailedGlobal.get()) {
            return null;
        }
        final int n = xs.length;
        java.util.List<double[]> salida = new java.util.ArrayList<>(trees.size());
        synchronized (candado()) {
            for (OrganelliumDfClCompiler.Compiled t : trees) {
                if (t == null || t.columnSlots != 0 || !PROGRAMS.containsKey(keyOf(t))) {
                    return null;
                }
            }
            IntBuffer bErr = BufferUtils.createIntBuffer(1);
            ByteBuffer xBuf = BufferUtils.createByteBuffer(n * 4);
            ByteBuffer yBuf = BufferUtils.createByteBuffer(n * 4);
            ByteBuffer zBuf = BufferUtils.createByteBuffer(n * 4);
            xBuf.asIntBuffer().put(xs);
            yBuf.asIntBuffer().put(ys);
            zBuf.asIntBuffer().put(zs);
            long bufX = 0L;
            long bufY = 0L;
            long bufZ = 0L;
            java.util.List<long[]> ctx = new java.util.ArrayList<>(trees.size());
            try {
                bufX = anotarCreado(clCreateBuffer(dev.context(),
                        (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, xBuf, bErr));
                bufY = anotarCreado(clCreateBuffer(dev.context(),
                        (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, yBuf, bErr));
                bufZ = anotarCreado(clCreateBuffer(dev.context(),
                        (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, zBuf, bErr));
                if (bufX == 0L || bufY == 0L || bufZ == 0L) {
                    return null;
                }
                for (OrganelliumDfClCompiler.Compiled t : trees) {
                    long out = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY,
                            (long) n * outputElementBytes(t.fp32), bErr));
                    long memo = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_WRITE,
                            memoBytes(t, n), bErr));
                    if (out == 0L || memo == 0L) {
                        soltar(out);
                        soltar(memo);
                        return null;
                    }
                    ctx.add(new long[]{out, memo});
                    ClProgram cp = PROGRAMS.get(keyOf(t));
                    long kern = cp.kernelT();
                    clSetKernelArg1p(kern, 0, bufX);
                    clSetKernelArg1p(kern, 1, bufY);
                    clSetKernelArg1p(kern, 2, bufZ);
                    clSetKernelArg1p(kern, 3, cp.bufP());
                    clSetKernelArg1p(kern, 4, cp.bufO());
                    clSetKernelArg1p(kern, 5, cp.bufA());
                    clSetKernelArg1p(kern, 6, cp.bufL());
                    clSetKernelArg1p(kern, 7, cp.bufScratch());
                    clSetKernelArg1i(kern, 8, gridBaseX);
                    clSetKernelArg1i(kern, 9, gridBaseZ);
                    clSetKernelArg1i(kern, 10, cellW);
                    clSetKernelArg1p(kern, 11, out);
                    clSetKernelArg1i(kern, 12, n);
                    clSetKernelArg1p(kern, 13, memo);
                    PointerBuffer gws = memCallocPointer(1);
                    gws.put(0, nextPow2((int) Math.min(Integer.MAX_VALUE, workItems(n))));
                    try {
                        check(clEnqueueNDRangeKernel(cola(dev), kern, 1, (PointerBuffer) null,
                                gws, (PointerBuffer) null, (PointerBuffer) null,
                                (PointerBuffer) null), "NDRange onda");
                    } finally {
                        // [DELTA] (2026-10-30) memoria NATIVA: se libera tambien si el encolado lanza (o_-)
                        memFree(gws);
                    }
                }
                // UN finish para toda la onda: aqui es donde se acaba la serializacion. (•_•)
                check(clFinish(cola(dev)), "finish onda");
                for (int i = 0; i < trees.size(); i++) {
                    OrganelliumDfClCompiler.Compiled t = trees.get(i);
                    ByteBuffer outBuf = allocOutput(n, t.fp32);
                    check(clEnqueueReadBuffer(cola(dev), ctx.get(i)[0], true, 0, outBuf,
                            (PointerBuffer) null, (PointerBuffer) null), "read onda");
                    salida.add(readOutput(outBuf, n, t.fp32));
                }
                evalCalls.incrementAndGet();
                evalSamples.addAndGet((long) n * trees.size());
                return salida;
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU dfcl] onda fallo: {}", t.toString());
                return null;
            } finally {
                soltar(bufX);
                soltar(bufY);
                soltar(bufZ);
                for (long[] c : ctx) {
                    soltar(c[0]);
                    soltar(c[1]);
                }
            }
        }
    }

    /**
     * [DELTA] (2026-10-28, ADR-0027 D1/E3) UN LOTE DE ARBOLES **EN VUELO**: kernels encolados y
     * copias pedidas a la cola de descarga, con NADA leido todavia.
     *
     * <p>POR QUE: `evalTreesMany` termina en `clFinish` + N readbacks bloqueantes. Eso obliga al
     * llamador a pararse justo cuando la GPU empieza. Con el lote en vuelo, la CPU puede hacer su
     * trabajo (en `tablasEn` son ~8 ms de tablas por columna) mientras la GPU calcula y la copia
     * viaja. `recogerLote` es la UNICA espera.
     */
    /**
     * [DELTA] (2026-10-28) Kill switch del `clFinish` del camino de densidad. **Default: se
     * mantiene el viejo (true)** hasta que su A/B lo tumbe; con `false` el orden lo garantiza la
     * lectura bloqueante que viene justo despues. (x_x)
     */
    public static final boolean DF_FINISH =
            !"false".equalsIgnoreCase(System.getProperty("organellium.gpu.df.finish", "true"));

    /**
     * [DELTA] (2026-10-28) Kill switch del lote en vuelo (ADR-0027 E3).
     * [DELTA] (2026-11-01) EL LECTOR ERA EL VIEJO (`Boolean.parseBoolean`): con el `-D...=1` del
     * banco el flag quedaba **APAGADO en silencio** (landmine 72) => los dos brazos del A/B de
     * `lote.async` corrieron el MISMO camino y su "NEUTRAL" nunca probo nada. Ahora va por el
     * lector canonico. (x_x)
     */
    public static final boolean LOTE_ASYNC = OrganelliumFlags.getBoolean(
            "organellium.gpu.lote.async", false);

    /**
     * [DELTA] (2026-11-03) LAS ESCRITURAS DE COORDENADAS NO BLOQUEAN (`organellium.gpu.escritura.async`,
     * default ON con kill-switch).
     *
     * <p><b>POR QUE</b>: `evalLotesDirecto` hace 3 escrituras por arbol y las hacia con
     * {@code blocking = true}. En una cola <b>in-order</b> una escritura bloqueante no vuelve hasta
     * que termina TODO lo encolado antes: con 5 arboles son <b>15 barreras</b> + el `clFinish`, para
     * 5 kernels de ~216 work-items. El comentario decia "UN drenaje para toda la celda" y habia 16.
     *
     * <p>La cola in-order ya garantiza que la escritura se ejecuta antes del kernel que lee el
     * mismo buffer, asi que {@code false} es EXACTAMENTE equivalente. El precio es uno: <b>la
     * memoria del host tiene que seguir viva hasta el `clFinish`</b> (LWJGL no la retiene; si el
     * `ByteBuffer` se recolecta con la transferencia en vuelo, el Cleaner libera la memoria y la
     * copia lee basura). Por eso `evalLotesDirecto` guarda los buffers en `vivos` hasta el drenaje.
     * (x_x)
     */
    public static final boolean ESCRITURA_ASYNC = OrganelliumFlags.getBoolean(
            "organellium.gpu.escritura.async", true);

    public static final class Lote {
        final Arena arena;
        final long big;
        /**
         * [DELTA] (2026-11-01) {@code true} = `big` lo creo ESTE lote (`clCreateBuffer`) y lo
         * libera el (`clReleaseMemObject`), no la arena. Es lo que permite dejar el lote en VRAM
         * sin que la arena le de el mismo `cl_mem` a otro que lo pise mientras el kernel que lo
         * lee sigue en la cola. (o_-)
         */
        final boolean bigPropio;
        java.nio.ByteBuffer out;
        final int[] offsets;
        final int[] bytesPorArbol;
        final java.util.List<OrganelliumDfClCompiler.Compiled> trees;
        final java.util.List<long[]> temporales;
        final int n;
        final long bytes;
        /** Evento de la ULTIMA copia de la concatenacion: el consumidor espera a ESTE, no a la cola. (o_-) */
        final PointerBuffer evento;
        /** [DELTA] Un lote se suelta UNA vez (recoger o soltar son excluyentes). (x_x) */
        boolean soltado;

        Lote(Arena arena, long big, long bytes, int[] offsets, int[] bytesPorArbol,
             java.util.List<OrganelliumDfClCompiler.Compiled> trees,
             java.util.List<long[]> temporales, int n, PointerBuffer evento, boolean bigPropio) {
            this.arena = arena;
            this.big = big;
            this.bigPropio = bigPropio;
            // [DELTA] (2026-11-01) Aqui habia un `this.out = out;` que se asignaba a si mismo (el
            // parametro no existia): el campo se queda en null hasta que `recogerLote` lo llena, que
            // es justo lo que pasa. Se deja explicito para que no parezca que falta algo. (o_O)
            this.out = null;
            this.offsets = offsets;
            this.bytesPorArbol = bytesPorArbol;
            this.trees = trees;
            this.temporales = temporales;
            this.n = n;
            this.bytes = bytes;
            this.evento = evento;
        }

        /** Valores por arbol (mismo orden que la lista de arboles). (o_-) */
        public int size() {
            return this.trees.size();
        }
    }


    /**
     * [DELTA] (2026-10-28) `evalTreesMany` SIN ESPERAR (misma matematica, misma salida): encola
     * los kernels con su evento y pide cada copia a la COLA DE DESCARGA con `event_wait_list` =
     * el kernel que la produce. Devuelve el lote en vuelo o {@code null} (el llamador cae al
     * camino bloqueante de siempre).
     */
    public static Lote evalTreesManyEncolar(
            java.util.List<OrganelliumDfClCompiler.Compiled> trees,
            int[] xs, int[] ys, int[] zs,
            int gridBaseX, int gridBaseZ, int cellW, int colY) {
        return evalTreesManyEncolar(trees, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY, false);
    }

    /**
     * [DELTA] (2026-11-01) El mismo lote, pero con `big` PROPIO cuando el llamador NO va a leerlo
     * (se lo va a quedar un kernel). Con `bigPropio` el buffer no sale de la arena y no puede
     * reutilizarlo otro mientras el consumidor lo lee: lo libera {@link #soltarLote} y el
     * `clReleaseMemObject` es seguro aunque el kernel siga en la cola (el comando retiene el
     * objeto). (o_-)
     */
    public static Lote evalTreesManyEncolar(
            java.util.List<OrganelliumDfClCompiler.Compiled> trees,
            int[] xs, int[] ys, int[] zs,
            int gridBaseX, int gridBaseZ, int cellW, int colY, boolean bigPropio) {
        int prio = OrganelliumGpuDispatcher.prioridadActual();
        return OrganelliumGpuDispatcher.ejecutar(prio,
                () -> encolarLoteDirecto(trees, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY,
                        bigPropio));
    }

    static Lote encolarLoteDirecto(
            java.util.List<OrganelliumDfClCompiler.Compiled> trees,
            int[] xs, int[] ys, int[] zs,
            int gridBaseX, int gridBaseZ, int cellW, int colY, boolean bigPropio) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (trees == null || trees.isEmpty() || !dev.isAvailable() || buildFailedGlobal.get()) {
            return null;
        }
        final int n = xs.length;
        long tCuerpo = GpuPeajes.t0();   // [DELTA] 28/10: cuerpo del encolado (x_x)
        try {
            synchronized (candado()) {
                for (OrganelliumDfClCompiler.Compiled t : trees) {
                    if (t == null || t.columnSlots != 0 || !PROGRAMS.containsKey(keyOf(t))) {
                        return null;
                    }
                }
                ByteBuffer xBuf = BufferUtils.createByteBuffer(n * 4);
                ByteBuffer yBuf = BufferUtils.createByteBuffer(n * 4);
                ByteBuffer zBuf = BufferUtils.createByteBuffer(n * 4);
                xBuf.asIntBuffer().put(xs);
                yBuf.asIntBuffer().put(ys);
                zBuf.asIntBuffer().put(zs);
                Arena arena = arenaDeHilo();
                java.util.List<long[]> salidas = new java.util.ArrayList<>(trees.size());
                java.util.List<OrganelliumDfClCompiler.Compiled> hechos =
                        new java.util.ArrayList<>(trees.size());
                java.util.List<long[]> temporales = new java.util.ArrayList<>(trees.size());
                long bufX = arena.tomar(dev, Arena.PUNTOS, (long) n * 4);
                long bufY = arena.tomar(dev, Arena.PUNTOS, (long) n * 4);
                long bufZ = arena.tomar(dev, Arena.PUNTOS, (long) n * 4);
                // [DELTA] (2026-10-30) `big` y `entregado` viven FUERA del `try` para que el
                // `finally` pueda devolver a la arena todo lo prestado cuando el metodo sale por un
                // `return null` (que NO pasa por el `catch`). (x_x)
                long big = 0L;
                // [DELTA] (2026-11-01) El evento de la ultima copia vive FUERA del `try` para que
                // el `finally` lo pueda liberar cuando el metodo sale por un `return null`. (x_x)
                PointerBuffer evento = null;
                boolean entregado = false;
                try {
                    if (bufX == 0L || bufY == 0L || bufZ == 0L) {
                        return null;
                    }
                    long tUp = GpuPeajes.t0();
                    check(clEnqueueWriteBuffer(cola(dev), bufX, false, 0, xBuf,
                            (PointerBuffer) null, (PointerBuffer) null), "subir x");
                    check(clEnqueueWriteBuffer(cola(dev), bufY, false, 0, yBuf,
                            (PointerBuffer) null, (PointerBuffer) null), "subir y");
                    check(clEnqueueWriteBuffer(cola(dev), bufZ, false, 0, zBuf,
                            (PointerBuffer) null, (PointerBuffer) null), "subir z");
                    GpuPeajes.hito(GpuPeajes.LOTE_UP, tUp);
                    GpuPeajes.escritura((long) n * 12L);
                    for (OrganelliumDfClCompiler.Compiled t : trees) {
                        long bytes = (long) n * outputElementBytes(t.fp32);
                        long out = arena.tomar(dev, Arena.SALIDA, bytes);
                        long memo = arena.tomar(dev, Arena.MEMO, memoBytes(t, n));
                        if (out == 0L || memo == 0L) {
                            // [DELTA] (2026-10-30) `devolver` acepta 0: lo que si se tomo vuelve a
                            // la arena. Antes este `return null` dejaba el `out` o el `memo` que si
                            // existia sin dueno. (x_x)
                            arena.devolver(Arena.SALIDA, out);
                            arena.devolver(Arena.MEMO, memo);
                            return null;
                        }
                        // [DELTA] (2026-10-30) SE APUNTAN ANTES DE ENCOLAR: si el encolado lanzaba,
                        // `out` y `memo` no estaban en ninguna lista y se perdian (la arena los daba
                        // por prestados y nadie los devolvia). (x_x)
                        salidas.add(new long[]{out, bytes});
                        temporales.add(new long[]{out, memo});
                        hechos.add(t);
                        ClProgram cp = PROGRAMS.get(keyOf(t));
                        long kern = cp.kernelT();
                        clSetKernelArg1p(kern, 0, bufX);
                        clSetKernelArg1p(kern, 1, bufY);
                        clSetKernelArg1p(kern, 2, bufZ);
                        clSetKernelArg1p(kern, 3, cp.bufP());
                        clSetKernelArg1p(kern, 4, cp.bufO());
                        clSetKernelArg1p(kern, 5, cp.bufA());
                        clSetKernelArg1p(kern, 6, cp.bufL());
                        clSetKernelArg1p(kern, 7, cp.bufScratch());
                        clSetKernelArg1i(kern, 8, gridBaseX);
                        clSetKernelArg1i(kern, 9, gridBaseZ);
                        clSetKernelArg1i(kern, 10, cellW);
                        clSetKernelArg1p(kern, 11, out);
                        clSetKernelArg1i(kern, 12, n);
                        clSetKernelArg1p(kern, 13, memo);
                        PointerBuffer gws = memCallocPointer(1);
                        gws.put(0, nextPow2((int) Math.min(Integer.MAX_VALUE, workItems(n))));
                        long tKer = GpuPeajes.t0();
                        try {
                            check(clEnqueueNDRangeKernel(cola(dev), kern, 1, (PointerBuffer) null,
                                    gws, (PointerBuffer) null, (PointerBuffer) null,
                                    (PointerBuffer) null), "NDRange lote");
                        } finally {
                            // [DELTA] (2026-10-30) memoria NATIVA: se libera tambien si el encolado lanza (o_-)
                            memFree(gws);
                        }
                        GpuPeajes.hito(GpuPeajes.LOTE_KER, tKer);
                    }
                    // [DELTA] (2026-10-28) UNA SOLA LECTURA: medido `loteCop=18 ms` para 10
                    // `clEnqueueReadBuffer` (~1,8 ms POR LLAMADA, no por byte). Se concatenan las
                    // N salidas en VRAM con `clEnqueueCopyBuffer` (device->device, no toca al host)
                    // y se lee UN bloque. 10 lecturas -> 1. (x_x)
                    long total = 0L;
                    for (long[] o : salidas) {
                        total += o[1];
                    }
                    // [DELTA] (2026-11-01) DOS DUENOS para `big`: la arena cuando el llamador lo va
                    // a LEER (`recogerLote`) y el propio lote cuando se lo va a quedar un KERNEL.
                    // El segundo caso no puede pasar por la arena: otro `tomar` del mismo hilo le
                    // daria el mismo `cl_mem` y lo pisaria mientras el consumidor lo lee. (x_x)
                    if (bigPropio) {
                        java.nio.IntBuffer bErrBig = BufferUtils.createIntBuffer(1);
                        big = clCreateBuffer(dev.context(), (long) CL_MEM_READ_WRITE,
                                Math.max(8L, total), bErrBig);
                        if (bErrBig.get(0) != CL_SUCCESS) {
                            big = 0L;
                        }
                    } else {
                        big = arena.tomar(dev, Arena.SALIDA, Math.max(8L, total));
                    }
                    if (big == 0L) {
                        return null;
                    }
                    // [DELTA] (2026-11-01) EL EVENTO DE LA ULTIMA COPIA. Sin el, el consumidor que
                    // vive en OTRA cola (el kernel de reglas va por `dev.queue()`) tendria que
                    // `clFinish` la cola del lote para saber que `big` esta lleno: eso es
                    // exactamente el round-trip que se quiere quitar. Con el evento, la espera la
                    // hace la GPU (`event_wait_list`) y el host solo despacha. (o_O)
                    evento = bigPropio ? memCallocPointer(1) : null;
                    int[] offsets = new int[salidas.size()];
                    int[] lens = new int[salidas.size()];
                    long off = 0L;
                    for (int i = 0; i < salidas.size(); i++) {
                        long b = salidas.get(i)[1];
                        boolean ultima = i == salidas.size() - 1;
                        check(clEnqueueCopyBuffer(cola(dev), salidas.get(i)[0], big, 0L, off, b,
                                (PointerBuffer) null, ultima ? evento : null), "concatenar");
                        offsets[i] = (int) off;
                        lens[i] = (int) b;
                        off += b;
                    }
                    // [DELTA] (2026-10-28) SIN LECTURA AQUI, y ademas BLOQUEANTE al recoger:
                    // medido que `clEnqueueReadBuffer(blocking=false)` paga un staging que este
                    // driver cobra carisimo (320 KB = 10 ms), mientras el banco del repo mide
                    // 1,05 MB bloqueantes en 0,28 ms. Se aplaza la lectura (para solapar) y se hace
                    // por el camino barato cuando el dato ya esta. (x_x)
                    long tCop = GpuPeajes.t0();
                    GpuPeajes.hito(GpuPeajes.LOTE_COP, tCop);
                    evalCalls.incrementAndGet();
                    evalSamples.addAndGet((long) n * trees.size());
                    // [DELTA] (2026-10-30) A partir de aqui los buffers los posee el `Lote` y los
                    // devuelve `recogerLote` (o `soltarLote` si no se lee). (o_-)
                    entregado = true;
                    return new Lote(arena, big, off, offsets, lens, hechos, temporales, n, evento,
                            bigPropio);
                } catch (Throwable t) {
                    LOGGER.warn("[W-GPU dfcl] lote en vuelo fallo: {}", t.toString());
                    return null;
                } finally {
                    arena.devolver(Arena.PUNTOS, bufX);
                    arena.devolver(Arena.PUNTOS, bufY);
                    arena.devolver(Arena.PUNTOS, bufZ);
                    if (!entregado) {
                        // [DELTA] (2026-10-30) LA DEVOLUCION VIVE AQUI, NO EN EL `catch`. Antes solo
                        // devolvia el `catch`, y los `return null` (memo==0, big==0) NO pasan por el
                        // catch: se llevaban `out`, `memo` y `big` a la tumba con la arena creyendolos
                        // prestados (un `cl_mem` de MB por lote fallido, para siempre). (x_x)
                        for (long[] o : salidas) {
                            arena.devolver(Arena.SALIDA, o[0]);
                        }
                        for (long[] tp : temporales) {
                            arena.devolver(Arena.MEMO, tp[1]);
                        }
                        // [DELTA] (2026-11-01) `big` tiene dos duenos: si es propio se libera, si
                        // salio de la arena se devuelve. Liberarlo por la arena seria un doble
                        // free y devolver uno propio dejaria la arena con un `cl_mem` ajeno. (x_x)
                        if (bigPropio) {
                            if (big != 0L) {
                                clReleaseMemObject(big);
                            }
                        } else {
                            arena.devolver(Arena.SALIDA, big);
                        }
                        if (evento != null) {
                            memFree(evento);
                        }
                    }
                }
            }
        } finally {
            GpuPeajes.hito(GpuPeajes.LOTE_CUERPO, tCuerpo);
        }
    }


    /**
     * [DELTA] (2026-10-28) LA UNICA ESPERA del lote: una por arbol, ya con la copia encolada desde
     * hace rato. Devuelve los valores o {@code null} si algo no cuadra.
     */
    public static java.util.List<double[]> recogerLote(Lote p) {
        if (p == null) {
            return null;
        }
        java.util.List<double[]> salida = new java.util.ArrayList<>(p.size());
        java.nio.ByteBuffer host = BufferUtils.createByteBuffer((int) p.bytes);
        try {
            long t = System.nanoTime();
            int e = clEnqueueReadBuffer(cola(OrganelliumGpuDevice.get()), p.big, true, 0, host,
                    (PointerBuffer) null, (PointerBuffer) null);
            GpuPeajes.lectura(p.bytes, t);
            if (e != CL_SUCCESS) {
                LOGGER.warn("[W-GPU dfcl] recoger lote: lectura={}", e);
                return null;
            }
            p.out = host;
            for (int i = 0; i < p.size(); i++) {
                java.nio.ByteBuffer sl = p.out.duplicate();
                sl.position(p.offsets[i]);
                sl.limit(p.offsets[i] + p.bytesPorArbol[i]);
                java.nio.ByteBuffer trozo = sl.slice();
                // [DELTA] (2026-10-28) `ByteBuffer.slice()` NACE EN BIG_ENDIAN por spec (ignora el
                // orden del original). Sin esta linea los float salian con los bytes invertidos y
                // el terreno cambiaba en 1.669 de 196.608 bloques (dirt vs stone en la piel). (x_x)
                trozo.order(p.out.order());
                salida.add(readOutput(trozo, p.n, p.trees.get(i).fp32));
            }
            return salida;
        } finally {
            soltarLote(p);
        }
    }

    /**
     * [DELTA] (2026-11-01) SUELTA EL LOTE SIN LEERLO: lo que usa el camino que se queda el buffer
     * en VRAM. No espera a nadie a proposito: lo que se devuelve a la arena ya no lo va a escribir
     * nadie (las copias de la concatenacion van en la cola del hilo, in-order) y el `big` propio lo
     * libera el refcount de OpenCL cuando el kernel que lo lee termine. (o_O)
     */
    public static void soltarLote(Lote p) {
        if (p == null || p.soltado) {
            return;
        }
        p.soltado = true;
        try {
            if (p.bigPropio) {
                if (p.big != 0L) {
                    clReleaseMemObject(p.big);
                }
            } else {
                p.arena.devolver(Arena.SALIDA, p.big);
            }
            for (long[] t2 : p.temporales) {
                p.arena.devolver(Arena.SALIDA, t2[0]);
                p.arena.devolver(Arena.MEMO, t2[1]);
            }
        } finally {
            if (p.evento != null) {
                // [DELTA] (2026-11-01) El EVENTO tambien se libera: `memFree` solo suelta el
                // `PointerBuffer` del host, el `cl_event` lo retiene el contexto hasta que se
                // suelta y uno por celda es una fuga que no se ve en el heap. (x_x)
                long ev = p.evento.get(0);
                if (ev != 0L) {
                    org.lwjgl.opencl.CL10.clReleaseEvent(ev);
                }
                memFree(p.evento);
            }
        }
    }


    /** [DELTA] (2026-10-30) Arenas vivas por hilo (para cerrar las de hilos muertos). (o_-) */
    private static final java.util.concurrent.ConcurrentHashMap<Thread, Arena> ARENA_VIVAS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * [DELTA] (2026-10-26) ARENA DE BUFFERS POR HILO (pieza 4 del modelo de concurrencia).
     *
     * <p>POR QUE: cada lote creaba 5 buffers con {@code COPY_HOST_PTR} y los liberaba al final
     * (x, y, z, salida, memo). A 300-500 puntos el coste del buffer pesa mas que el computo, y con
     * 4-6 lotes por celda eso es una sangria. Aqui los buffers se piden y se devuelven a una lista
     * libre por hilo; solo se crean cuando no hay uno del tamano.
     *
     * <p>SEGURIDAD: los buffers se devuelven SIEMPRE despues del drenaje y del readback (el
     * `finally` de cada via), asi que dos lotes del mismo ciclo nunca comparten buffer. La arena es
     * `ThreadLocal`: un hilo nunca ve los buffers de otro.
     *
     * <p>ROL: la lista es por rol (puntos / salida / memo) para no entregar un buffer de salida
     * como puntos. Todos se crean `READ_WRITE` (un buffer reciclado no puede llevar el flag
     * restrictivo del uso anterior).
     */
    private static final ThreadLocal<Arena> ARENA = ThreadLocal.withInitial(() -> {
        Arena a = new Arena(Thread.currentThread());
        ARENA_VIVAS.put(a.dueno, a);
        return a;
    });

    /**
     * [DELTA] (2026-10-30) La arena de ESTE hilo, podando antes las de los hilos que murieron.
     *
     * <p>POR QUE: el `ThreadLocal` descarta la arena SIN `close()` cuando el hilo muere (L41 en
     * estado puro: "un cache por hilo no es un free"). Una arena guarda hasta `TOPE` buffers por
     * rol y no los suelta nunca, asi que cada hilo muerto se lleva su memoria nativa. Se poda aqui,
     * que es el unico sitio por el que pasan los dos usuarios de la arena (`evalLotes` y
     * `encolarLoteDirecto`). (x_x)
     */
    private static Arena arenaDeHilo() {
        Arena mia = ARENA.get();
        if (ARENA_VIVAS.size() > 1) {
            for (var e : ARENA_VIVAS.entrySet()) {
                Arena a = e.getValue();
                if (a == mia || a.dueno.isAlive() || !ARENA_VIVAS.remove(a.dueno, a)) {
                    continue;
                }
                a.cerrar();
            }
        }
        return mia;
    }

    /** [DELTA] (2026-10-26) Lista libre de buffers por hilo (ver `ARENA`). */
    static final class Arena {
        private static final int PUNTOS = 0;
        private static final int SALIDA = 1;
        private static final int MEMO = 2;
        /** Tope de buffers guardados por rol: mas alla se liberan (no crecer sin freno). */
        private static final int TOPE = 32;

        private final java.util.ArrayList<long[]>[] libres;
        private final java.util.HashMap<Long, Long> tam = new java.util.HashMap<>();
        /** [DELTA] (2026-10-30) El hilo dueno: una arena no se comparte (ver `ARENA_VIVAS`). (o_-) */
        private final Thread dueno;

        @SuppressWarnings("unchecked")
        Arena(Thread dueno) {
            this.dueno = dueno;
            this.libres = new java.util.ArrayList[]{new java.util.ArrayList<>(),
                    new java.util.ArrayList<>(), new java.util.ArrayList<>()};
        }

        /**
         * [DELTA] (2026-10-30) Suelta TODOS los buffers libres de la arena (hilo muerto).
         *
         * <p>Solo los de la lista libre: un buffer prestado se devuelve en el `finally` de su
         * dispatch, y si el hilo murio con uno en la mano lo acaba soltando el driver al cerrar el
         * contexto. Lo que se arregla aqui es lo que la arena RETIENE sin dueno vivo. (o_-)
         */
        void cerrar() {
            for (var lista : libres) {
                for (long[] par : lista) {
                    soltar(par[0]);
                }
                lista.clear();
            }
            tam.clear();
        }

        /** Un buffer del rol con capacidad >= {@code bytes}; 0 si no se puede crear. */
        long tomar(OrganelliumGpuDevice dev, int rol, long bytes) {
            long pedido = Math.max(4096L, siguientePotencia(bytes));
            var lista = libres[rol];
            int mejor = -1;
            long mejorBytes = Long.MAX_VALUE;
            for (int i = 0; i < lista.size(); i++) {
                long b = lista.get(i)[1];
                if (b >= pedido && b < mejorBytes) {
                    mejor = i;
                    mejorBytes = b;
                }
            }
            if (mejor >= 0) {
                return lista.remove(mejor)[0];
            }
            IntBuffer bErr = BufferUtils.createIntBuffer(1);
            long buf = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_WRITE, pedido, bErr));
            if (buf == 0 || bErr.get(0) != CL_SUCCESS) {
                if (buf != 0) {
                    soltar(buf);
                }
                return 0;
            }
            tam.put(buf, pedido);
            return buf;
        }

        void devolver(int rol, long buf) {
            if (buf == 0) {
                return;
            }
            Long bytes = tam.get(buf);
            if (bytes == null) {
                soltar(buf);
                return;
            }
            var lista = libres[rol];
            if (lista.size() >= TOPE) {
                tam.remove(buf);
                soltar(buf);
                return;
            }
            lista.add(new long[]{buf, bytes});
        }

        static long siguientePotencia(long v) {
            long p = 4096L;
            while (p < v && p > 0) {
                p <<= 1;
            }
            return p > 0 ? p : v;
        }
    }

    /**
     * [DELTA] (2026-10-26) EL LOTE DE LA CELDA: N arboles, cada uno con SU conjunto de puntos, con
     * **UN solo drenaje**.
     *
     * <p>POR QUE: el acuifero pedia 5 evaluaciones por celda encadenadas (`e`, `d`, `f` en una
     * onda; luego `s` y `l` sueltas) y cada una era un dispatch + `clFinish` + readback. Las cinco
     * son INDEPENDIENTES (la cadena solo era un `== null` para caer a CPU): con una sola espera,
     * la celda pasa de 3 drenajes a 1.
     *
     * <p>RESTRICCION: todos los arboles sin slots de columna (`columnSlots == 0`), porque
     * `col_fill` necesita grid por lote. Los ruidos del acuifero cumplen. Si no, se devuelve null y
     * el llamador usa el camino de siempre.
     */
    public static java.util.List<double[]> evalLotes(
            java.util.List<OrganelliumDfClCompiler.Compiled> trees,
            java.util.List<int[]> xss, java.util.List<int[]> yss, java.util.List<int[]> zss,
            int gridBaseX, int gridBaseZ, int cellW, int colY) {
        int prio = OrganelliumGpuDispatcher.prioridadActual();
        return OrganelliumGpuDispatcher.ejecutar(prio, () -> evalLotesDirecto(
                trees, xss, yss, zss, gridBaseX, gridBaseZ, cellW, colY));
    }

    static java.util.List<double[]> evalLotesDirecto(
            java.util.List<OrganelliumDfClCompiler.Compiled> trees,
            java.util.List<int[]> xss, java.util.List<int[]> yss, java.util.List<int[]> zss,
            int gridBaseX, int gridBaseZ, int cellW, int colY) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        int lotes = trees == null ? 0 : trees.size();
        if (lotes == 0 || xss.size() != lotes || yss.size() != lotes || zss.size() != lotes
                || !dev.isAvailable() || buildFailedGlobal.get()) {
            return null;
        }
        for (int i = 0; i < lotes; i++) {
            OrganelliumDfClCompiler.Compiled t = trees.get(i);
            if (t == null || t.columnSlots != 0) {
                return null;
            }
            if (xss.get(i).length != yss.get(i).length || xss.get(i).length != zss.get(i).length) {
                return null;
            }
        }
        Arena arena = arenaDeHilo();
        java.util.List<long[]> pedidos = new java.util.ArrayList<>(lotes * 5);
        // [DELTA] (2026-11-03) LOS BUFFERS DEL HOST DE LAS ESCRITURAS ASINCRONAS. Tienen que seguir
        // vivos hasta el `clFinish`: si el GC se lleva uno con la transferencia en vuelo, el Cleaner
        // suelta la memoria nativa y la copia lee basura (no es un crash limpio). (x_x)
        java.util.List<ByteBuffer> vivos = new java.util.ArrayList<>(lotes * 3);
        boolean drenado = false;
        java.util.List<double[]> salida =
                new java.util.ArrayList<>(java.util.Collections.nCopies(lotes, (double[]) null));
        synchronized (candado()) {
            try {
                for (int i = 0; i < lotes; i++) {
                    OrganelliumDfClCompiler.Compiled t = trees.get(i);
                    ClProgram cp = PROGRAMS.get(keyOf(t));
                    if (cp == null) {
                        cp = getOrBuild(dev, t);   // primer uso: compilar aqui, no caer a CPU
                    }
                    if (cp == null) {
                        return null;
                    }
                    int n = xss.get(i).length;
                    if (n == 0) {
                        salida.set(i, new double[0]);
                        continue;
                    }
                    long bufX = arena.tomar(dev, Arena.PUNTOS, (long) n * 4);
                    long bufY = arena.tomar(dev, Arena.PUNTOS, (long) n * 4);
                    long bufZ = arena.tomar(dev, Arena.PUNTOS, (long) n * 4);
                    long bufOut = arena.tomar(dev, Arena.SALIDA, (long) n * outputElementBytes(t.fp32));
                    long bufMemo = arena.tomar(dev, Arena.MEMO, memoBytes(t, n));
                    pedidos.add(new long[]{Arena.PUNTOS, bufX});
                    pedidos.add(new long[]{Arena.PUNTOS, bufY});
                    pedidos.add(new long[]{Arena.PUNTOS, bufZ});
                    pedidos.add(new long[]{Arena.SALIDA, bufOut});
                    pedidos.add(new long[]{Arena.MEMO, bufMemo});
                    if (bufX == 0 || bufY == 0 || bufZ == 0 || bufOut == 0 || bufMemo == 0) {
                        return null;
                    }
                    vivos.add(escribirInts(dev, bufX, xss.get(i)));
                    vivos.add(escribirInts(dev, bufY, yss.get(i)));
                    vivos.add(escribirInts(dev, bufZ, zss.get(i)));
                    long kern = cp.kernelT();
                    clSetKernelArg1p(kern, 0, bufX);
                    clSetKernelArg1p(kern, 1, bufY);
                    clSetKernelArg1p(kern, 2, bufZ);
                    clSetKernelArg1p(kern, 3, cp.bufP());
                    clSetKernelArg1p(kern, 4, cp.bufO());
                    clSetKernelArg1p(kern, 5, cp.bufA());
                    clSetKernelArg1p(kern, 6, cp.bufL());
                    clSetKernelArg1p(kern, 7, cp.bufScratch());
                    clSetKernelArg1i(kern, 8, gridBaseX);
                    clSetKernelArg1i(kern, 9, gridBaseZ);
                    clSetKernelArg1i(kern, 10, cellW);
                    clSetKernelArg1p(kern, 11, bufOut);
                    clSetKernelArg1i(kern, 12, n);
                    clSetKernelArg1p(kern, 13, bufMemo);
                    PointerBuffer gws = memCallocPointer(1);
                    gws.put(0, nextPow2((int) Math.min(Integer.MAX_VALUE, workItems(n))));
                    try {
                        check(clEnqueueNDRangeKernel(cola(dev), kern, 1, (PointerBuffer) null,
                                gws, (PointerBuffer) null, (PointerBuffer) null,
                                (PointerBuffer) null), "NDRange lote");
                    } finally {
                        // [DELTA] (2026-10-30) memoria NATIVA: se libera tambien si el encolado lanza (o_-)
                        memFree(gws);
                    }
                }
                // UN drenaje para toda la celda.
                check(clFinish(cola(dev)), "finish lote");
                drenado = true;   // [DELTA] (2026-11-03) ya no hay transferencias en vuelo (o_-)
                int j = 0;
                for (int i = 0; i < lotes; i++) {
                    OrganelliumDfClCompiler.Compiled t = trees.get(i);
                    int n = xss.get(i).length;
                    if (n == 0) {
                        continue;
                    }
                    long bufOut = pedidos.get(j + 3)[1];
                    j += 5;
                    ByteBuffer outBuf = allocOutput(n, t.fp32);
                    check(clEnqueueReadBuffer(cola(dev), bufOut, true, 0, outBuf,
                            (PointerBuffer) null, (PointerBuffer) null), "read lote");
                    salida.set(i, readOutput(outBuf, n, t.fp32));
                }
                evalCalls.incrementAndGet();
                long muestras = 0;
                for (int[] xs : xss) {
                    muestras += xs.length;
                }
                evalSamples.addAndGet(muestras);
                // [DELTA] (2026-10-26) SENAL DE TRATAMIENTO: si esta linea no aparece, el lote de
                // celda no entro y el A/B seria de humo (el bug de flags que ya costo corridas).
                if (N_LOTES.incrementAndGet() <= 8) {
                    LOGGER.info("[W-GPU dfcl] lote de celda: {} arboles, {} muestras, UN drenaje",
                            lotes, muestras);
                }
                return salida;
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU dfcl] lote de celda fallo: {}", t.toString());
                return null;
            } finally {
                // [DELTA] (2026-11-03) Si salimos por error con escrituras asincronas en vuelo,
                // se drena ANTES de soltar nada: los `ByteBuffer` de `vivos` mueren aqui y la
                // arena puede reusar los `cl_mem`. Sin este finish, el host libera memoria que el
                // driver todavia esta leyendo. (x_x)
                if (!drenado && !vivos.isEmpty()) {
                    try {
                        clFinish(cola(dev));
                    } catch (Throwable ignored) {
                        // si el finish falla, el contexto esta roto: no hay nada que salvar
                    }
                }
                vivos.clear();
                for (long[] p : pedidos) {
                    arena.devolver((int) p[0], p[1]);
                }
            }
        }
    }

    /**
     * [DELTA] (2026-10-26) Sube un `int[]` a un buffer ya reservado (arena).
     * [DELTA] (2026-11-03) YA NO BLOQUEA por defecto (ver {@link #ESCRITURA_ASYNC}) y DEVUELVE el
     * `ByteBuffer` del host: el que llama esta OBLIGADO a retenerlo hasta el `clFinish`, porque
     * LWJGL no lo hace y el Cleaner liberaria la memoria con la transferencia en vuelo. (x_x)
     */
    private static ByteBuffer escribirInts(OrganelliumGpuDevice dev, long buf, int[] datos) {
        ByteBuffer b = BufferUtils.createByteBuffer(datos.length * 4);
        b.asIntBuffer().put(datos);
        long t0 = GpuPeajes.t0();
        boolean bloqueante = !ESCRITURA_ASYNC;
        check(clEnqueueWriteBuffer(cola(dev), buf, bloqueante, 0, b,
                (PointerBuffer) null, (PointerBuffer) null), "write ints");
        if (bloqueante) {
            GpuPeajes.escrituraBloqueante(datos.length * 4L, t0);
        } else {
            GpuPeajes.escritura(datos.length * 4L);
        }
        return b;
    }

    /**
     * WG-D: variante batch de dispatch. Concatena todos los arreglos de coordenadas
     * en un solo set de buffers CL, llama al kernel UNA vez, y devuelve los
     * resultados fragmentados por chunk.
     *
     * <p>Asumimos mismo {@code tree} (mismo kernel, mismas estructuras). Esto es
     * valido porque el dispatch se serializa por la GPU_LOCK y el caller agrupa
     * por sig antes de llegar aca.
     *
     * <p>Parametros de grid (por chunk): cada lote tiene su propio (gridBaseX,
     * gridBaseZ, cellW, colY). Para col_fill necesitamos que el scratch sea
     * cargado UNA vez por lote, o que cada lote tenga su propio scratch. Como
     * colcache depende del chunk (no es compartible entre chunks), y el scratch
     * se resetea entre dispatches por vanilla, usamos UNA pasada de col_fill por
     * LOTE (N dispatches internos antes del df_eval global). Esta N repeticiones
     * siguen siendo amortizadas vs el df_eval gigante.
     *
     * <p>Optimizacion: el df_eval kernel evalua N*K puntos en una sola llamada.
     * Como las caches columnares son por-chunk (first-Y-wins), las pasamos
     * como buffers efimeros y df_eval usa las del primer chunk via setKernelArg
     * (las coordenadas determinan a que chunk pertenece cada punto via los arrays
     * x/y/z).
     */
    private static java.util.List<double[]> dispatchBatch(OrganelliumGpuDevice dev, ClProgram cp,
                                                          OrganelliumDfClCompiler.Compiled tree,
                                                          java.util.List<int[]> xsBatch,
                                                          java.util.List<int[]> ysBatch,
                                                          java.util.List<int[]> zsBatch,
                                                          java.util.List<int[]> gridBatch) {
        int nBatches = xsBatch.size();
        int[] lengths = new int[nBatches];
        long totalN = 0;
        for (int b = 0; b < nBatches; b++) {
            lengths[b] = xsBatch.get(b).length;
            totalN += lengths[b];
        }
        if (totalN == 0 || totalN > Integer.MAX_VALUE) return null;
        int n = (int) totalN;

        // Concatenar coordenadas en buffers contiguos.
        int[] xs = new int[n], ys = new int[n], zs = new int[n];
        int[] xOff = new int[nBatches + 1];
        for (int b = 0; b < nBatches; b++) {
            int[] sb = xsBatch.get(b), yb = ysBatch.get(b), zb = zsBatch.get(b);
            System.arraycopy(sb, 0, xs, xOff[b], lengths[b]);
            System.arraycopy(yb, 0, ys, xOff[b], lengths[b]);
            System.arraycopy(zb, 0, zs, xOff[b], lengths[b]);
            xOff[b + 1] = xOff[b] + lengths[b];
        }

        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        ByteBuffer xBuf = BufferUtils.createByteBuffer(n * 4);
        ByteBuffer yBuf = BufferUtils.createByteBuffer(n * 4);
        ByteBuffer zBuf = BufferUtils.createByteBuffer(n * 4);
        xBuf.asIntBuffer().put(xs);
        yBuf.asIntBuffer().put(ys);
        zBuf.asIntBuffer().put(zs);

        long bufX = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, xBuf, bErr));
        long bufY = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, yBuf, bErr));
        long bufZ = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, zBuf, bErr));
        long bufOut = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_WRITE_ONLY,
                (long) n * outputElementBytes(tree.fp32), bErr));
        // [DELTA] (2026-10-22) E4: scratch de memoizacion (ver dispatch()).
        long bufMemo = anotarCreado(clCreateBuffer(dev.context(), (long) CL_MEM_READ_WRITE,
                memoBytes(tree, n), bErr));
        if (bufX == 0 || bufY == 0 || bufZ == 0 || bufOut == 0 || bufMemo == 0
                || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU dfcl] batch createBuffer fallo (err={})", bErr.get(0));
            releaseAll(bufX, bufY, bufZ, bufOut, bufMemo);
            return null;
        }

        long kern = cp.kernelT();
        // [DELTA] (2026-10-26) El scratch de columna es POR HILO (ver `scratchDeHilo`).
        final long scratch = cp.columnSlots() > 0
                ? scratchDeHilo(dev, cp, tree.fp32) : cp.bufScratch();
        try {
            // Pasada 1 por lote: col_fill (solo si el arbol tiene caches de columna).
            // Cada lote tiene su gridBaseX/Z/cellW/colY. Si no hay slots (FP32 puro),
            // saltamos este bloque entero.
            if (cp.columnSlots() > 0) {
                for (int b = 0; b < nBatches; b++) {
                    int[] grid = gridBatch.get(b);
                    int gridBaseX = grid[0], gridBaseZ = grid[1], cellW = grid[2], colY = grid[3];
                    IntBuffer metaBuf = BufferUtils.createIntBuffer(5)
                            .put(gridBaseX).put(gridBaseZ).put(cellW).put(colY)
                            .put(cp.columnSlots()).flip();
                    long bufMeta = anotarCreado(clCreateBuffer(dev.context(),
                            (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, metaBuf, bErr));
                    if (bufMeta == 0) {
                        // [DELTA] (2026-10-30) DOBLE FALLO, igual que en `dispatch`: (a) soltaba
                        // x,y,z,salida AQUI y el `finally` del metodo las volvia a soltar; (b) NO
                        // soltaba `bufMemo`. Ahora manda el `finally`. (x_x)
                        return null;
                    }
                    try {
                        clSetKernelArg1p(cp.colKernelT(), 0, scratch);
                        clSetKernelArg1p(cp.colKernelT(), 1, bufMeta);
                        clSetKernelArg1p(cp.colKernelT(), 2, cp.bufP());
                        clSetKernelArg1p(cp.colKernelT(), 3, cp.bufO());
                        clSetKernelArg1p(cp.colKernelT(), 4, cp.bufA());
                        clSetKernelArg1p(cp.colKernelT(), 5, cp.bufL());
                        PointerBuffer gwsCol = memCallocPointer(1);
                        gwsCol.put(0, 32);
                        try {
                            check(clEnqueueNDRangeKernel(cola(dev), cp.colKernelT(), 1,
                                    (PointerBuffer) null, gwsCol, (PointerBuffer) null,
                                    (PointerBuffer) null, (PointerBuffer) null), "batch col NDRange");
                        } finally {
                            // [DELTA] (2026-10-30) memoria NATIVA: se libera tambien si lanza (o_-)
                            memFree(gwsCol);
                        }
                    } finally {
                        soltar(bufMeta);
                    }
                }
            }

            clSetKernelArg1p(kern, 0, bufX);
            clSetKernelArg1p(kern, 1, bufY);
            clSetKernelArg1p(kern, 2, bufZ);
            clSetKernelArg1p(kern, 3, cp.bufP());
            clSetKernelArg1p(kern, 4, cp.bufO());
            clSetKernelArg1p(kern, 5, cp.bufA());
            clSetKernelArg1p(kern, 6, cp.bufL());
            clSetKernelArg1p(kern, 7, scratch);
            // Grid params del PRIMER lote (el scratch solo contiene su colcache, valido
            // solo para ese chunk). NOTA: si el batch contiene multiples chunks, las
            // esquinas de los demas lotes NO usaran colcache correcto. En FP32 (sin
            // colcache) el scratch es passthrough -> funciona bien. En FP64, usamos
            // una pasada col_fill POR LOTE para mantener paridad (bucle arriba).
            int[] grid0 = gridBatch.get(0);
            clSetKernelArg1i(kern, 8, grid0[0]);
            clSetKernelArg1i(kern, 9, grid0[1]);
            clSetKernelArg1i(kern, 10, grid0[2]);
            clSetKernelArg1p(kern, 11, bufOut);
            clSetKernelArg1i(kern, 12, n);
            clSetKernelArg1p(kern, 13, bufMemo);

            PointerBuffer gws = memCallocPointer(1);
            // [DELTA] PUNTOS_POR_HILO puntos por work-item => un work-item por cada K puntos.
        gws.put(0, nextPow2((int) Math.min(Integer.MAX_VALUE, workItems(n))));
            try {
                check(clEnqueueNDRangeKernel(cola(dev), kern, 1, (PointerBuffer) null,
                        gws, (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null), "batch NDRange");
            } finally {
                // [DELTA] (2026-10-30) memoria NATIVA: se libera tambien si el encolado lanza (o_-)
                memFree(gws);
            }
            check(clFinish(cola(dev)), "batch finish");

            ByteBuffer outBuf = allocOutput(n, tree.fp32);
            check(clEnqueueReadBuffer(cola(dev), bufOut, true, 0, outBuf,
                    (PointerBuffer) null, (PointerBuffer) null), "batch read");
            double[] flat = readOutput(outBuf, n, tree.fp32);

            java.util.List<double[]> results = new java.util.ArrayList<>(nBatches);
            for (int b = 0; b < nBatches; b++) {
                double[] r = new double[lengths[b]];
                System.arraycopy(flat, xOff[b], r, 0, lengths[b]);
                results.add(r);
            }

            evalCalls.incrementAndGet();
            evalSamples.addAndGet(n);
            return results;
        } catch (Throwable t) {
            if (t.toString().contains("-36") && dev.recreateQueueIfBroken()) {
                LOGGER.warn("[W-GPU dfcl] batch queue recreada - reintento");
                return dispatchBatch(dev, cp, tree, xsBatch, ysBatch, zsBatch, gridBatch);
            }
            LOGGER.warn("[W-GPU dfcl] batch fallo (fallback Java): {}", t.toString());
            return null;
        } finally {
            releaseAll(bufX, bufY, bufZ, bufOut);
            soltar(bufMemo);
        }
    }

    /** [DELTA] (2026-10-22) Bytes del scratch de memoizacion por punto (minimo 8: nunca 0). */
    private static long memoBytes(OrganelliumDfClCompiler.Compiled tree, int n) {
        int k = tree.memoSlots;
        if (k <= 0) {
            return 8L;
        }
        return (long) n * k * (tree.fp32 ? 4 : 8);
    }

    /** Extrae los NoiseParameters de un NoiseHolder (para construir hojas en tests). */
    public static Object holderParams(Object noiseHolder) throws Exception {
        if (mHolderNoiseParams == null) {
            mHolderNoiseParams = noiseHolder.getClass().getMethod("noiseData");
        }
        return mHolderNoiseParams.invoke(noiseHolder);
    }

    private static void check(int err, String what) {
        if (err != CL_SUCCESS) throw new IllegalStateException("OpenCL " + what + " err=" + err);
    }

    private static void releaseAll(long... bufs) {
        for (long b : bufs) {
            soltar(b);
        }
    }

    /**
     * [DELTA] GPU-R: sube un array de parametros/valores con el tipo ESCALAR que el kernel lee.
     *
     * <p>El `double`-&gt;`float` de FP32 (OrganelliumDfClCompiler:841) NO afecta solo a la salida:
     * reescribe tambien las hojas de ruido, las splines y los punteros de parametros
     * (`allOxys`, `allAmps`, `leafParams`, `colScratch`). Si el host sube esos buffers como
     * `double` mientras el kernel los lee como `float*`, el ruido entero sale MAL (mismo valor
     * para coordenadas distintas: medido, 15/16 entradas identicas). Esta funcion es el unico
     * lugar donde se decide el ancho de esos arrays.
     */
    private static ByteBuffer toParamBuffer(double[] arr) {
        return toParamBuffer(arr, OrganelliumDfClCompiler.FP32);
    }

    /**
     * [DELTA] (2026-10-21) El ancho de los PARAMETROS segun la precision DEL ARBOL.
     *
     * <p>Este es EL lugar donde se decide el ancho de los arrays de parametros (perms, oxys,
     * amps, leafParams). Si el kernel es fp32 y el host los sube como double, el kernel lee
     * parametros basura: "el ruido entero sale MAL (mismo valor para coordenadas distintas:
     * medido, 15/16 entradas identicas)".
     */
    private static ByteBuffer toParamBuffer(double[] arr, boolean fp32) {
        ByteBuffer bb = BufferUtils.createByteBuffer(arr.length * outputElementBytes(fp32));
        if (fp32) {
            FloatBuffer fb = bb.asFloatBuffer();
            for (int i = 0; i < arr.length; i++) {
                fb.put(i, (float) arr[i]);
            }
        } else {
            bb.asDoubleBuffer().put(arr);
        }
        return bb;
    }

    private static int nextPow2(int v) {
        int p = 1;
        while (p < v) p <<= 1;
        return Math.max(p, 1);
    }

    private static long clProgramFromSourceOrDisk(OrganelliumGpuDevice dev, String source,
                                                  boolean arbolFp32) {
        if (buildFailedGlobal.get()) return 0;
        // [DELTA] (2026-10-30) `devBuf` es memoria NATIVA (`memCallocPointer`) y se liberaba a mano
        // en TRES salidas; cualquier `return`/excepcion que no fuera una de ellas (o un
        // `clBuildProgram` que lanza) dejaba 16 B por programa. Ahora vive fuera del `try` y lo
        // suelta el `finally`. (o_-)
        PointerBuffer devBuf = null;
        try {
            IntBuffer sErr = BufferUtils.createIntBuffer(1);
            devBuf = memCallocPointer(1);
            devBuf.put(0, dev.device());

            // === G5 adelantado: CACHE DE BINARIOS DE PROGRAMA (patron C2ME ShaderCacheManager) ===
            // clBuildProgram del arbol overworld tarda ~4 MINUTOS en driver NVIDIA.
            // Guardamos el binario compilado en disco; el arranque siguiente carga en ms.
            // Clave: sha256(fuente) + identidad device/driver -> invalidacion automatica
            // si cambia kernel, GPU o driver. Cualquier fallo => fallback transparente
            // a compilacion desde fuente (nunca rompe el pipeline).
            String opciones = opcionesPara(source, arbolFp32);
            byte[] diskBin = loadCachedBinary(dev, source, opciones);
            if (diskBin != null) {
                ByteBuffer binBuf = BufferUtils.createByteBuffer(diskBin.length).put(diskBin).flip();
                IntBuffer binStatus = BufferUtils.createIntBuffer(1);
                long progBin = anotarCreado(clCreateProgramWithBinary(dev.context(), devBuf,
                        binBuf, binStatus, sErr));
                if (progBin != 0 && sErr.get(0) == CL_SUCCESS && binStatus.get(0) == CL_BUILD_SUCCESS) {
                    // Binarios NO requieren recompilar; build vacio registra el ejecutable.
                    // OJO LWJGL: el overload CharSequence NO acepta null (value.length()).
                    // "" == sin opciones en los tres vendors.
                    int bErr = clBuildProgram(progBin, devBuf, "", null, 0);
                    if (bErr == CL_SUCCESS) {
                        // PROGRAMS lo registra getOrBuild
                        // [DELTA] (2026-10-26) L9: la opcion REAL tambien en el cache-hit (el
                        // A/B de `build.opt.small` exige ver el estado en TODOS los arranques).
                        LOGGER.info("[W-GPU dfcl] programa arbol cargado desde CACHE DE BINARIOS"
                                + " ({} bytes, opciones='{}')", diskBin.length, opciones);
                        return progBin;
                    }
                }
                soltarPrograma(progBin);
                // [DELTA] (2026-10-30) AQUI HABIA UN `memFree(binStatus)` Y ERA UN DOBLE FREE:
                // `BufferUtils.createIntBuffer` es `ByteBuffer.allocateDirect` (memoria de la JVM,
                // verificable en `lwjgl-3.3.3`: `createByteBuffer` -> `ByteBuffer.allocateDirect`),
                // NO `memAlloc`. El `free()` de `nmemFree` libera lo que el Cleaner del ByteBuffer
                // vuelve a liberar en el GC => corrupcion del monton nativo. Lo cobra el GC; aqui no
                // se toca. (x_x)
                LOGGER.info("[W-GPU dfcl] binario en disco inutilizable; recompilando fuente");
            }
            // =====================================================================================

            long prog = anotarCreado(clCreateProgramWithSource(dev.context(), new CharSequence[]{source}, sErr));
            if (prog == 0 || sErr.get(0) != CL_SUCCESS) {
                LOGGER.error("[W-GPU dfcl] createProgramWithSource fallo (err={})", sErr.get(0));
                soltarPrograma(prog);
                buildFailedGlobal.set(true);
                return 0;
            }
            // FIX 1-ULP: division float correctly-rounded (spec permite ~2.5 ulp sin el).
            // SIN -cl-opt-disable: el build tarda mas (~13 min UNA vez por fuente),
            // PERO la ejecucion del kernel gigante cae de 1.07 s/dispatch a orden ms
            // (micro-bench GpuDispatchCostTest: opt-disable era 42x sobre presupuesto).
            // El cache de binarios absorbe el build caro: se paga una sola vez.
            int buildErr = clBuildProgram(prog, devBuf, opciones, null, 0);
            if (buildErr != CL_SUCCESS && !opciones.equals(BUILD_OPTIONS)) {
                // [DELTA] (2026-10-26) RETRY ESTABLE: el err=-11 de NVIDIA matando un build
                // OPTIMIZADO no puede tumbar la GPU entera (buildFailedGlobal = mundo a CPU).
                // El mismo handle se re-builda con las opciones heredadas; si eso pasa, el
                // binario estable manda y la cache lo recuerda. La falsacion del gigante
                // (umbral subido) necesita este seguro. (⌒‿⌒)
                LOGGER.warn("[W-GPU dfcl] build optimizado fallo (err={}) en fuente {} chars;"
                        + " reintento con opciones estables", buildErr, source.length());
                dev.logBuildError(prog, buildErr);
                opciones = BUILD_OPTIONS;
                buildErr = clBuildProgram(prog, devBuf, opciones, null, 0);
                if (buildErr == CL_SUCCESS) {
                    LOGGER.info("[W-GPU dfcl] RETRY estable OK: este programa queda"
                            + " opt-disable para siempre (clave de cache propia)");
                }
            }
            if (buildErr != CL_SUCCESS) {
                dev.logBuildError(prog, buildErr);
                soltarPrograma(prog);
                buildFailedGlobal.set(true);
                return 0;
            }
            saveCachedBinary(dev, source, prog, opciones);
            // PROGRAMS lo registra getOrBuild
            // [DELTA] (2026-10-26) L9: la linea que delata las opciones REALES con las que
            // este programa concreto se compilo (el A/B de `build.opt.small` exige verla).
            LOGGER.info("[W-GPU dfcl] programa arbol compilado OK ({} chars, opciones='{}')",
                    source.length(), opciones);
            return prog;
        } catch (Throwable t) {
            LOGGER.error("[W-GPU dfcl] carga/compilacion fallo: {}", t.toString());
            buildFailedGlobal.set(true);
            return 0;
        } finally {
            // [DELTA] (2026-10-30) UNICA salida de `devBuf` (memoria nativa de LWJGL). (o_-)
            if (devBuf != null) {
                memFree(devBuf);
            }
        }
    }

    // ------------------------------------------------------------------
    // Cache de binarios en disco. Directorio: -Dorganellium.gpu.cacheDir
    // (default build/organellium-cl-cache relativo al CWD del proceso).
    // ------------------------------------------------------------------

    private static Path cacheDir() {
        return Paths.get(System.getProperty("organellium.gpu.cacheDir",
                "build/organellium-cl-cache"));
    }

    /** Opciones de build - UNICA fuente de verdad (flags + clave de cache de binarios). */
    private static final String BUILD_OPTIONS =
            OrganelliumDfClCompiler.FP32
                    // Hallazgo WG-C: el optimizador de NVIDIA muere silencioso
                    // (err=-11, log vacio) sobre el kernel gigante EN CUALQUIER modo.
                    // opt-disable = camino estable conocido; FP32 baja el costo
                    // por punto ~30x vs FP64 (870us -> teorico ~30us).
                    ? "-cl-opt-disable"
                    : "-cl-fp32-correctly-rounded-divide-sqrt -cl-opt-disable";

    /**
     * [DELTA] (2026-10-26) R2-c1: optimizar los arboles dfcl PEQUENOS. El censo de `tabla`
     * (`censo_tabla`) dijo que `rejilla+ruidos` es el 58 % del cubo, y ese muestreo son
     * programas dfcl CHICOS (un NormalNoise envuelto) que heredaron `-cl-opt-disable` de la
     * muerte de NVIDIA (err=-11) sobre el arbol GIGANTE de 284 KB (95663fe52, 26-08-2026).
     * La pena era solo para el gigante; los chicos pueden optimizar.
     *
     * <p>MEDIDO (`opt_small_ab` r8 NEUTRAL; `opt_small_r16` OK_B): tabla mediana -28 %,
     * celda total mediana -10 %, tasa **+9,5 %** (60,0 vs 54,8, sigma A 1,5) cuando el device
     * se acerca a la rodilla. A r8 no compraba: con CONCURRENCIA ~3 de 5 el GPU-ms extra no
     * se convertia en tasa (L0: menos TRABAJO, mismo MURO si no llenas el server).
     *
     * <p>DEFAULT ON (2026-10-26) tras el A/B de r16; kill switch por si un driver nuevo revive
     * el err=-11 en fuentes chicas. SOLO EN FP32: el modo fp64 conserva el contrato 1:1
     * bit-exacto de los tests (`BlendedNoiseBitExactTest`), que una contraccion FMA del
     * optimizador podria romper.
     */
    private static final boolean OPT_SMALL =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.build.opt.small", "true"));
    /** [DELTA] (2026-10-26) UMBRAL=64 KB es el REINO DE contract=off. Medido en la bateria
     *  (26-10, con `contract=off` en TODO): las fuentes chicas optimizan Y conservan la puerta
     *  bit-exacta (`BlendedNoiseBitExactTest` verde); el gigante (273 K chars) muere con
     *  err=-11 CON `contract=off` (el driver lo rechaza en fuentes grandes) y el retry desde
     *  fuente tarda ~4 min. Con la opcion pelada (sin contract) el gigante SII compila (54 s,
     *  dispatch -88 % en `GpuDispatchCostTest`) pero rompe la bit-exactitud chica. HONESTO:
     *  default 64 KB (lo verificado en verde). La OPTIMIZACION DEL GIGANTE es hipotesis viva
     *  con umbral subido por flag - su gate (ResidenteParidad + ReadbackParity + bit-exactas)
     *  se dirime en corridas aparte, no a mitad de campana. TODO: si el gate del gigante da
     *  verde con opcion pelada, subir el default y borrar la duda. (μ_μ)
     *
     * <p>[DELTA] (2026-11-03) <b>UMBRAL 64 KB -&gt; 256 KB. EL GATE DIO VERDE Y EL NUMERO ES
     * ENORME.</b> El umbral se calibro cuando el arbol del TABLERO no existia como tal; hoy es
     * {@code initialDensityWithoutJaggedness} en fp32 = <b>193 KB</b> (189 KB con el aligerado),
     * o sea que se quedaba FUERA por 3x y pagaba {@code -cl-opt-disable}. Medido con
     * {@code DfClCosteFijoTest} (GTX 1060, fp32, quemando el reloj, 3 reps, 16384 puntos):
     * <ul>
     *   <li>opt-disable: <b>23,4 ms</b> de kernel (22,75 / 23,19 / 24,25);</li>
     *   <li>optimizado: <b>1,2 ms</b> (1,22 / 1,19 / 1,15) = <b>19x</b>. Build 11-15 s, UNA vez,
     *       y el binario se cachea en disco.</li>
     * </ul>
     * Y NO hace falta el aligerado para que el optimizador sobreviva (193 KB compila igual:
     * 1,24 vs 1,12 ms, dentro del ruido): el que moria con err=-11 es el arbol de 247-283 KB, que
     * en el juego es <b>fp64</b> ({@code compile(root)} con {@code FP32=false}) y por tanto NO
     * entra en esta rama nunca. El modo fp64 sigue con {@code -cl-opt-disable} y su contrato 1:1.
     *
     * <p>Si algun dia una fuente fp32 de 256 KB muere con err=-11, el fallo es GRACIOSO (el build
     * no llega, {@code evalTree} devuelve null y el mundo va a CPU) y se baja por flag. (^o^)
     */
    private static final int OPT_SMALL_UMBRAL = Integer.getInteger(
            "organellium.gpu.build.opt.umbral", 256 * 1024);

    /** Opciones REALES para una fuente y la PRECISION DEL ARBOL (unica clave de cache).
     *  [DELTA] (2026-10-26) La guarda correcta es POR ARBOL (`Compiled.fp32`), no el flag
     *  global ni el tamano a secas. Medido en la bateria:
     *  - optimizar un arbol fp64 (el de `BlendedNoiseBitExactTest`, `compile(bn)`) ROMPE su
     *    contrato 1:1 (FMA del clang) => rojo. Los fp64 son los gates bit-exactos: quietos.
     *  - los arboles del coral se compilan EXPLICITOS fp32 (`compile(df, null, true)` en
     *    RuidosGpu/Coral): su producto YA solto la paridad 1:1 al elegir f32 (regla 19), y son
     *    los que valen el +9,5 % de `opt_small_r16`. A ellos va la optimizacion.
     *  - el GIGANTE va por `compile(root)` = global FP32 = FALSE en el juego => fp64 =>
     *    opt-disable estable, ni lo roza. (Adios a la tormenta err=-11 que tumbo
     *    `LatticeParidad` y `GpuReadbackParity` en la bateria con contract=off.)
     *  `buildProgramFromSource(source)` (CornerCache/SurfaceRuleKernels, sin Compiled) pasa
     *  false: camino heredado intacto, cero cambio de comportamiento ahi. (μ_μ)
     */
    static String opcionesPara(String source, boolean arbolFp32) {
        if (OPT_SMALL && arbolFp32 && source != null && source.length() < OPT_SMALL_UMBRAL) {
            // FIX 1-ULP: correctamente-rounded en la rama optimizada; la contraccion mul+add
            // a FMA es ACCEPTABLE aqui (arbol fp32: contrato = determinismo + compatibilidad).
            return "-cl-fp32-correctly-rounded-divide-sqrt";
        }
        // fp64 (contrato 1:1) o bandera apagada: camino heredado (estable / bit-exacto).
        return BUILD_OPTIONS;
    }

    /** Marca de opciones de build EN LA CLAVE de cache de binarios (por opciones reales). */
    private static String marcadorOpciones(String opciones) {
        return "\nBUILD_OPTS:" + opciones
                + (OrganelliumDfClCompiler.FP32 ? "|fp32" : "|fp64") + "\n";
    }

    /** sha256 hex de un string (clave de cache). */
    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode()); // nunca deberia pasar
        }
    }

    /** Identidad device+driver para invalidar la cache al cambiar hardware/software. */
    private static String deviceIdentity(OrganelliumGpuDevice dev) {
        try {
            ByteBuffer nameB = BufferUtils.createByteBuffer(256);
            PointerBuffer ret = memCallocPointer(1);
            clGetDeviceInfo(dev.device(), CL_DEVICE_NAME, nameB, ret);
            byte[] nb = new byte[(int) ret.get(0)];
            nameB.flip().get(nb);
            memFree(ret);
            String name = new String(nb, java.nio.charset.StandardCharsets.US_ASCII).trim();

            ByteBuffer verB = BufferUtils.createByteBuffer(256);
            ret = memCallocPointer(1);
            clGetDeviceInfo(dev.device(), CL_DRIVER_VERSION, verB, ret);
            byte[] vb = new byte[(int) ret.get(0)];
            verB.flip().get(vb);
            memFree(ret);
            String ver = new String(vb, java.nio.charset.StandardCharsets.US_ASCII).trim();
            return name + "|" + ver;
        } catch (Throwable t) {
            return "unknown-device";
        }
    }

    private static byte[] loadCachedBinary(OrganelliumGpuDevice dev, String source, String opciones) {
        try {
            Path f = cacheDir().resolve(
                    sha256(source + marcadorOpciones(opciones) + deviceIdentity(dev)) + ".clbin");
            if (Files.isRegularFile(f)) {
                byte[] data = Files.readAllBytes(f);
                if (data.length > 0) return data;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void saveCachedBinary(OrganelliumGpuDevice dev, String source, long program,
                                         String opciones) {
        long dst = 0;
        PointerBuffer ptrArray = null;
        try {
            // CL_PROGRAM_BINARY_SIZES -> PointerBuffer de N devices.
            PointerBuffer sizes = memCallocPointer(1);
            int qErr = clGetProgramInfo(program, CL_PROGRAM_BINARY_SIZES, sizes, null);
            if (qErr != CL_SUCCESS || sizes.get(0) <= 0) {
                memFree(sizes);
                return;
            }
            int size = (int) sizes.get(0);
            memFree(sizes);

            // CL_PROGRAM_BINARIES: el driver espera param_value = array de PUNTEROS
            // destino ya asignados por nosotros (unsigned char**), NO bytes directos.
            dst = nmemAllocChecked(size);
            ptrArray = memCallocPointer(1);
            ptrArray.put(0, dst);
            int gErr = clGetProgramInfo(program, CL_PROGRAM_BINARIES, ptrArray, null);
            if (gErr != CL_SUCCESS) return;

            byte[] data = new byte[size];
            memByteBuffer(dst, size).get(data);

            Path dir = cacheDir();
            Files.createDirectories(dir);
            Path f = dir.resolve(
                    sha256(source + marcadorOpciones(opciones) + deviceIdentity(dev)) + ".clbin");
            Files.write(f, data);
            LOGGER.info("[W-GPU dfcl] binario guardado en cache ({} bytes): {}", data.length, f.getFileName());
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU dfcl] fallo guardando binario (no fatal): {}", t.toString());
        } finally {
            if (dst != 0) nmemFree(dst);
            if (ptrArray != null) memFree(ptrArray);
        }
    }

    /**
     * Evaluate surface rules on the GPU.
     * 
     * @param cp The compiled kernel program
     * @param biomes Biome IDs per column (16ÃƒÆ’Ã¢â‚¬â€16)
     * @param stoneDepth Stone depth below per column
     * @param waterHeight Water height per column
     * @param surfaceDepth Surface depth noise per column
     * @param noiseValues Surface noise secondary per column
     * @param palette Block state ID palette
     * @param blockStates Output: block state IDs per position
     * @param height Number of Y sections to evaluate
     * @param minHeight Minimum build height
     * @param stoneId Block state ID for stone
     * @param deepslateId Block state ID for deepslate
     * @param waterId Block state ID for water
     */
    public static void evalSurfaceRules(ClProgram cp,
                                        int[] biomes, int[] stoneDepth, int[] waterHeight,
                                        float[] surfaceDepth, float[] noiseValues,
                                        int[] palette, int[] blockStates,
                                        int height, int minHeight,
                                        int stoneId, int deepslateId, int waterId) {
        // [DELTA] FLANCO 2: el kernel de reglas es RUTA CRITICA si lo pide un cuadro.
        OrganelliumGpuDispatcher.ejecutar(OrganelliumGpuDispatcher.prioridadActual(), () -> {
            evalSurfaceRulesDirecto(cp, biomes, stoneDepth, waterHeight, surfaceDepth,
                    noiseValues, palette, blockStates, height, minHeight, stoneId, deepslateId,
                    waterId);
            return null;
        });
    }

    static void evalSurfaceRulesDirecto(ClProgram cp,
                                        int[] biomes, int[] stoneDepth, int[] waterHeight,
                                        float[] surfaceDepth, float[] noiseValues,
                                        int[] palette, int[] blockStates,
                                        int height, int minHeight,
                                        int stoneId, int deepslateId, int waterId) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || buildFailedGlobal.get()) return;
        
        synchronized (candado()) {
            long kern = cp.kernelT();
            if (kern == 0) return;
            
            // [DELTA] (2026-10-30) Los handles viven FUERA del `try` y se piden DENTRO del `try` que
            // tiene `finally`: antes se pedian ENTRE el `try` externo y el interno, asi que un fallo
            // a mitad de la lista dejaba vivos los anteriores (el `finally` ni estaba en alcance).
            // (x_x)
            long bufBiomes = 0;
            long bufStoneDepth = 0;
            long bufWaterHeight = 0;
            long bufSurfaceDepth = 0;
            long bufNoiseValues = 0;
            long bufPalette = 0;
            long bufBlockStates = 0;
            try {
                try {
                    // Allocate input buffers
                    bufBiomes = allocInts(biomes);
                    bufStoneDepth = allocInts(stoneDepth);
                    bufWaterHeight = allocInts(waterHeight);
                    bufSurfaceDepth = allocFloats(surfaceDepth);
                    bufNoiseValues = allocFloats(noiseValues);
                    bufPalette = allocInts(palette);
                    bufBlockStates = allocInts(new int[blockStates.length]);

                    // Set kernel arguments
                    clSetKernelArg1p(kern, 0, bufBiomes);
                    clSetKernelArg1p(kern, 1, bufStoneDepth);
                    clSetKernelArg1p(kern, 2, bufWaterHeight);
                    clSetKernelArg1p(kern, 3, bufSurfaceDepth);
                    clSetKernelArg1p(kern, 4, bufNoiseValues);
                    clSetKernelArg1p(kern, 5, bufPalette);
                    clSetKernelArg1p(kern, 6, bufBlockStates);
                    clSetKernelArg1i(kern, 7, height);
                    clSetKernelArg1i(kern, 8, minHeight);
                    clSetKernelArg1i(kern, 9, stoneId);
                    clSetKernelArg1i(kern, 10, deepslateId);
                    clSetKernelArg1i(kern, 11, waterId);
                    
                    // Dispatch: 256 work items (16ÃƒÆ’Ã¢â‚¬â€16 columns)
                    PointerBuffer gws = memCallocPointer(1);
                    gws.put(0, 256);
                    try {
                        check(clEnqueueNDRangeKernel(cola(dev), kern, 1,
                                (PointerBuffer) null, gws, (PointerBuffer) null,
                                (PointerBuffer) null, (PointerBuffer) null), "surface rules NDRange");
                    } finally {
                        // [DELTA] (2026-10-30) memoria NATIVA: se libera tambien si lanza (o_-)
                        memFree(gws);
                    }

                    check(clFinish(cola(dev)), "surface rules finish");

                    // Read results
                    ByteBuffer outBuf = BufferUtils.createByteBuffer(blockStates.length * 4);
                    check(clEnqueueReadBuffer(cola(dev), bufBlockStates, true, 0, outBuf,
                            (PointerBuffer) null, (PointerBuffer) null), "surface rules read");
                    IntBuffer ib = outBuf.asIntBuffer();
                    ib.get(blockStates);
                    
                    evalCalls.incrementAndGet();
                    evalSamples.addAndGet(256 * height);
                    
                } finally {
                    releaseAll(bufBiomes, bufStoneDepth, bufWaterHeight, bufSurfaceDepth,
                              bufNoiseValues, bufPalette, bufBlockStates);
                }
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU surface] dispatch fallo: {}", t.toString());
            }
        }
    }
    
    private static long allocInts(int[] arr) {
        ByteBuffer bb = BufferUtils.createByteBuffer(arr.length * 4);
        bb.asIntBuffer().put(arr);
        // [DELTA] (2026-10-30) `anotarCreado` para que el censo de handles de la clase vea tambien
        // esta via (reglas de superficie). (o_-)
        long buf = anotarCreado(clCreateBuffer(dev().context(), CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                bb, (IntBuffer) null));
        return buf;
    }

    private static long allocFloats(float[] arr) {
        ByteBuffer bb = BufferUtils.createByteBuffer(arr.length * 4);
        bb.asFloatBuffer().put(arr);
        // [DELTA] (2026-10-30) idem `allocInts`. (o_-)
        long buf = anotarCreado(clCreateBuffer(dev().context(), CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR,
                bb, (IntBuffer) null));
        return buf;
    }
    
    private static OrganelliumGpuDevice dev() {
        return OrganelliumGpuDevice.get();
    }
}
