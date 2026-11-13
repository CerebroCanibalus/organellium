// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import team.visceral.cytoplasm.telemetry.LatencyTracker;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.opencl.CL12.*;
import static org.lwjgl.system.MemoryUtil.*;

/**
 * [DELTA] W-GPU (G1): dispositivo OpenCL con enumeración defensiva.
 *
 * <p>REGLA DE ORO (lección G0): verificar TODO error code antes de usar un handle.
 * Un handle=0 que llega al driver = EXCEPTION_ACCESS_VIOLATION nativo sin stacktrace Java.
 *
 * <p>La GPU NUNCA toca estado de Minecraft (decisión D2 del plan W-GPU):
 * esta clase solo gestiona contexto/kernels/buffers y ejecución de funciones puras.
 *
 * <p>Thread-safety: la inicialización es lazy singleton; las colas OpenCL son
 * thread-safe por diseño (comandos encolados desde múltiples hilos).
 */
public final class OrganelliumGpuDevice {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    private static OrganelliumGpuDevice instance;
    private static boolean initAttempted = false;

    /** Estado de inicialización. */
    private final AtomicBoolean available = new AtomicBoolean(false);

    // Handles OpenCL (0 = inválido).
    private long platform = 0;
    private long device = 0;
    private long context = 0;
    private long queue = 0;

    /**
     * [DELTA] (2026-10-24) COLA DE FONDO: segunda in-order sobre el mismo contexto, para el
     * trabajo del despachador (ondas de regiones, FastNoise). Medido (`enqfin`): `fin` en ms
     * con spikes de 10-113 ms mientras el enqueue son us — la celda esperaba en SU `finish`
     * los kernels que el fondo habia encolado justo antes en la UNICA cola. Con dos colas,
     * el `finish` de la celda solo espera trabajo de la celda (el device serializa igual,
     * pero nadie paga backlog ajeno). Mismo contexto => buffers compartibles; el paso de
     * resultados sigue por el host (mapas Java), asi que no hay dependencia entre colas.
     * Lazy + fallback a la principal (si falla, todo sigue en una cola: correcto, mas lento).
     */
    private long bgQueue = 0;
    private volatile boolean bgAvisado = false;

    /**
     * [DELTA] (2026-10-26) COLA POR HILO DE TRABAJO (`organellium.gpu.cola.hilo`).
     *
     * <p>POR QUE (medido en `bloque3`, 1800x3): la produccion de celdas corre en
     * `organellium-corazon-*` (N rondas) y TODAS caian en `queue()`. Cada lote de densidad
     * termina en `clFinish`, que sobre una cola in-order es una BARRERA GLOBAL: un lote propio de
     * ~1,2 ms (sonda `LoteDensidadCurvaTest`) se mide a 20-45 ms en partida porque espera el
     * trabajo encolado por las otras rondas. El cubo `rinon` son 19-45 ms con el kernel en
     * 0,35 ms: la diferencia es backlog ajeno. Aqui cada hilo productor tiene SU cola y su
     * `finish` solo espera lo suyo.
     *
     * <p>ORDEN: cada cola es in-order y el resultado del lote cruza por el HOST (`double[]` de un
     * readback bloqueante), asi que no hay dependencia entre colas. Lo que SI se comparte son los
     * buffers estaticos del arbol (perms/oxys/amps/leafParams): son READ-ONLY => seguro. El
     * scratch de columna (`col_fill`) es READ_WRITE y por eso pasa a ser POR HILO
     * (`DfKernels.scratchDeHilo`): hoy lo salvaba la serializacion de la cola unica.
     *
     * <p>FUGAS: cada mundo lanza sus rondas, asi que las colas de hilos muertos se liberan al
     * pedir la siguiente (poda por `isAlive`): un handle por hilo vivo, no por mundo cargado.
     */
    private final java.util.concurrent.ConcurrentHashMap<Thread, Long> colasHilo =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * [DELTA] (2026-10-28, ADR-0027 D1) LA COLA DE DESCARGA: las copias device->host van por SU
     * cola, no por la de computo.
     *
     * <p>POR QUE: en una cola in-order una lectura espera TODO lo que se encolo antes (medido: 0 de
     * 37 lecturas llevan dependencia por evento). Con la copia en otra cola y `event_wait_list`
     * apuntando SOLO al kernel que la produce, la copia deja de ser una barrera de la cola de
     * computo. OpenCL 1.2 NO garantiza que sea otro MOTOR (D3D12 si): eso se MIDE con
     * `[peajes] msEsperar`, no se asume. (x_x)
     *
     * <p>In-order tambien: las copias de este hilo se ordenan entre si, que es lo que queremos.
     */
    public static final boolean DESCARGA_ASYNC =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.descarga.async", "false"));

    private final java.util.concurrent.ConcurrentHashMap<Thread, Long> colasBajada =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean bajadaAvisada;

    /**
     * [DELTA] (2026-11-12) COLA PROPIA DE LAS MENAS. Es G34 otra vez, con otro nombre: la cola del
     * hilo la comparten los arboles, los carvers y la superficie, y una lectura BLOQUEANTE espera a
     * TODO lo que haya delante. Medido en el primer A/B del enganche: 10 despachos por chunk a
     * ~2,5 ms de espera cada uno = +21 ms/chunk, o sea un 93 % MAS LENTO que vanilla. Con cola
     * dedicada la espera es solo la de nuestro kernel. (x_x)
     */
    private final java.util.concurrent.ConcurrentHashMap<Thread, Long> colasMenas =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean menasAvisada;
    private volatile boolean colaHiloAvisada = false;

    /**
     * [DELTA] (2026-10-26) Kill-switch de la cola por hilo. **DEFAULT ON desde el 2026-10-26**:
     * dejo de ser una optimizacion y pasa a ser REQUISITO del motor. Con `motor.demanda` el hilo de
     * worldgen calcula celdas; si comparte la cola (o el candado) con los demas, todo se serializa y
     * la carga del mundo se arrastra (medido: atascada al 2 %). Evidencia: 98 tests verdes con el
     * flag encendido + `run18` (637 chunks, cuadroNulo=0) y `motor100b` (1315 chunks).
     */
    public static final boolean COLA_HILO =
            !"false".equalsIgnoreCase(System.getProperty("organellium.gpu.cola.hilo", "true"));

    // Info del dispositivo (para telemetría/logs).
    private String deviceName = "unknown";
    private String deviceVendor = "unknown";
    /** [DELTA] (2026-10-23) OpenCL de la plataforma y driver (lista negra + clave de cache). */
    private String deviceVersion = "unknown";
    private String driverVersion = "unknown";
    private int computeUnits = 0;
    private int maxClockMHz = 0;
    private boolean fp64 = false;

    // Telemetría G1.
    public final AtomicLong selfTestsRun = new AtomicLong();
    public final AtomicLong selfTestsPassed = new AtomicLong();
    public final LatencyTracker kernelLatencyUs = new LatencyTracker();

    private OrganelliumGpuDevice() {
    }

    /**
     * Inicialización lazy. Intenta UNA vez; si falla, no reintenta (evita
     * spam de errores por chunk). Thread-safe via synchronized.
     */
    public static synchronized OrganelliumGpuDevice get() {
        if (!initAttempted) {
            initAttempted = true;
            instance = new OrganelliumGpuDevice();
            if (OrganelliumGpuConfig.enabled()) {
                try {
                    instance.init();
                } catch (Throwable t) {
                    LOGGER.warn("[W-GPU] inicializacion fallo, Tier 2 (CPU FastNoise) activo: {}",
                            t.toString());
                }
            } else {
                LOGGER.info("[W-GPU] deshabilitado por config (-Dorganellium.gpu={})",
                        OrganelliumGpuConfig.mode());
            }
        }
        return instance;
    }

    private void init() {
        int[] plCount = new int[1];
        int err = clGetPlatformIDs((PointerBuffer) null, plCount);
        if (err != CL_SUCCESS || plCount[0] == 0) {
            LOGGER.info("[W-GPU] sin plataformas OpenCL (err={}) - Tier 2 activo", err);
            return;
        }
        PointerBuffer plats = memCallocPointer(plCount[0]);
        err = clGetPlatformIDs(plats, (int[]) null);
        checkErr(err, "clGetPlatformIDs");

        // Buscar el primer dispositivo GPU con fp64 en cualquier plataforma.
        for (int p = 0; p < plCount[0] && !available.get(); p++) {
            platform = plats.get(p);
            int[] dCount = new int[1];
            err = clGetDeviceIDs(platform, CL_DEVICE_TYPE_GPU, (PointerBuffer) null, dCount);
            if (err != CL_SUCCESS || dCount[0] == 0) continue;

            PointerBuffer devs = memCallocPointer(dCount[0]);
            err = clGetDeviceIDs(platform, CL_DEVICE_TYPE_GPU, devs, (int[]) null);
            checkErr(err, "clGetDeviceIDs");

            for (int d = 0; d < dCount[0]; d++) {
                device = devs.get(d);
                long[] fp64Cfg = new long[1];
                err = clGetDeviceInfo(device, CL_DEVICE_DOUBLE_FP_CONFIG, fp64Cfg, (PointerBuffer) null);
                checkErr(err, "CL_DEVICE_DOUBLE_FP_CONFIG");
                if (fp64Cfg[0] == 0) {
                    LOGGER.info("[W-GPU] {} sin fp64 - descartado", queryInfoString(device, CL_DEVICE_NAME));
                    device = 0;
                    continue;
                }
                fp64 = true;
                deviceName = queryInfoString(device, CL_DEVICE_NAME);
                deviceVendor = queryInfoString(device, CL_DEVICE_VENDOR);
                // [DELTA] (2026-10-23) VERSION Y DRIVER: los necesita la lista negra de plataforma
                // (el mismo kernel se comporta distinto por generacion de GPU) y la clave del cache
                // de binarios de programa.
                deviceVersion = queryInfoString(device, CL_DEVICE_VERSION);
                driverVersion = queryInfoString(device, CL_DRIVER_VERSION);
                int[] cui = new int[1];
                clGetDeviceInfo(device, CL_DEVICE_MAX_COMPUTE_UNITS, cui, (PointerBuffer) null);
                computeUnits = cui[0];
                int[] clock = new int[1];
                clGetDeviceInfo(device, CL_DEVICE_MAX_CLOCK_FREQUENCY, clock, (PointerBuffer) null);
                maxClockMHz = clock[0];

                int[] ctxErr = new int[1];
                context = clCreateContext((PointerBuffer) null, devs, null, 0, ctxErr);
                if (context == 0 || ctxErr[0] != CL_SUCCESS) {
                    LOGGER.warn("[W-GPU] createContext fallo (err={}) - siguiente dispositivo", ctxErr[0]);
                    device = 0;
                    continue;
                }
                IntBuffer qErr = BufferUtils.createIntBuffer(1);
                queue = clCreateCommandQueue(context, device, GpuPerfil.propiedadesCola(), qErr);
                if (queue == 0 || qErr.get(0) != CL_SUCCESS) {
                    LOGGER.warn("[W-GPU] createCommandQueue fallo (err={}) - siguiente dispositivo", qErr.get(0));
                    cleanupContext();
                    device = 0;
                    continue;
                }
                available.set(true);
                break;
            }
        }
        memFree(plats);

        if (available.get()) {
            LOGGER.info("[W-GPU] Tier 1 ACTIVO: {} ({}) CUs={} clock={}MHz fp64={} [auto={}]",
                    deviceName, deviceVendor, computeUnits, maxClockMHz, fp64,
                    OrganelliumGpuConfig.mode());
            volcarCapacidades();
        } else {
            LOGGER.info("[W-GPU] sin dispositivo GPU compatible con fp64 - Tier 2 (CPU FastNoise) activo");
        }
    }

    /**
     * VUELCO DE CAPACIDADES (una vez, al arrancar): dice que palancas del API existen en ESTE driver.
     *
     * <p>POR QUE EXISTE: llevamos toda la campana decidiendo sin saberlo. El device reporta OpenCL 3.0
     * CUDA, pero lo que importa no es la version sino que caracteristicas concretas estan:</p>
     *
     * <ul>
     *   <li><b>SVM</b> (`CL_DEVICE_SVM_*`): si hay FINE-GRAIN, las lecturas bloqueantes desaparecen
     *       porque el kernel escribe directo en memoria del host. Si solo hay coarse-grain hay que
     *       mapear y desmapear, o sea los mismos viajes de ida y vuelta: NO ahorra nada.</li>
     *   <li><b>`cl_khr_command_buffer`</b>: N lanzamientos en UN envio al driver. Es la unica palanca
     *       que reduce comandos sin tocar la ventana de fase, y atacaria los 723 despachos.</li>
     *   <li><b>subgroups</b>: acelera los kernels de computo del coral, no la latencia.</li>
     * </ul>
     *
     * <p>Todo dentro de un `try`: si el driver no contesta se avisa y se sigue. Una sonda no puede
     * tumbar el arranque. (o_-)</p>
     */
    private void volcarCapacidades() {
        try {
            long[] wg = new long[1];
            clGetDeviceInfo(device, CL_DEVICE_MAX_WORK_GROUP_SIZE, wg, (PointerBuffer) null);
            String ext = queryInfoString(device, CL_DEVICE_EXTENSIONS);
            long svm = 0L;
            long[] svmBuf = new long[1];
            int e = clGetDeviceInfo(device, org.lwjgl.opencl.CL20.CL_DEVICE_SVM_CAPABILITIES, svmBuf,
                    (PointerBuffer) null);
            if (e == CL_SUCCESS) {
                svm = svmBuf[0];
            }
            long coarse = svm & org.lwjgl.opencl.CL20.CL_DEVICE_SVM_COARSE_GRAIN_BUFFER;
            long fino = svm & org.lwjgl.opencl.CL20.CL_DEVICE_SVM_FINE_GRAIN_BUFFER;
            long finoSis = svm & org.lwjgl.opencl.CL20.CL_DEVICE_SVM_FINE_GRAIN_SYSTEM;
            boolean cmd = ext != null && ext.contains("cl_khr_command_buffer");
            boolean sub = ext != null && ext.contains("cl_khr_subgroups");
            LOGGER.info("[W-GPU caps] maxWG={} svm={} coarse={} fineBuffer={} fineSystem={}"
                            + " cmdBuffer={} subgroups={} (svm solo ahorra si fineBuffer=1)",
                    wg[0], svm, coarse != 0, fino != 0, finoSis != 0, cmd, sub);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU caps] no se pudo volcar ({}); se sigue", t.toString());
        }
    }

    /**
     * Self-test G1: kernel trivial roundtrip (a[i]+1). Verifica compilación,
     * dispatch y transferencia de datos. Se llama desde gametest/harness.
     *
     * @return true si el roundtrip produce los valores esperados.
     */
    public boolean runSelfTest() {
        if (!available.get()) return false;
        selfTestsRun.incrementAndGet();

        String src = """
                __kernel void organellium_selftest(__global const float* a, __global float* out) {
                    out[get_global_id(0)] = a[get_global_id(0)] + 1.0f;
                }
                """;

        IntBuffer sErr = BufferUtils.createIntBuffer(1);
        long prog = clCreateProgramWithSource(context, new CharSequence[]{src}, sErr);
        if (prog == 0 || sErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU selftest] createProgramWithSource fallo (err={})", sErr.get(0));
            return false;
        }
        PointerBuffer devBuf = memCallocPointer(1);
        try {
            devBuf.put(0, device);
            int buildErr = clBuildProgram(prog, devBuf, "", null, 0);
            if (buildErr != CL_SUCCESS) {
                logBuildError(prog, buildErr);
                return false;
            }
        } finally {
            memFree(devBuf);
        }

        IntBuffer kErr = BufferUtils.createIntBuffer(1);
        long kern = clCreateKernel(prog, "organellium_selftest", kErr);
        if (kern == 0 || kErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU selftest] createKernel fallo (err={})", kErr.get(0));
            clReleaseProgram(prog);
            return false;
        }

        float[] input = {7.0f, 8.0f, 9.0f};
        ByteBuffer in = BufferUtils.createByteBuffer(12);
        in.asFloatBuffer().put(input);
        ByteBuffer out = BufferUtils.createByteBuffer(12);
        IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long bufIn = clCreateBuffer(context, (long) CL_MEM_READ_ONLY | (long) CL_MEM_COPY_HOST_PTR, in, bErr);
        long bufOut = clCreateBuffer(context, (long) CL_MEM_WRITE_ONLY, 12L, bErr);
        if (bufIn == 0 || bufOut == 0 || bErr.get(0) != CL_SUCCESS) {
            LOGGER.warn("[W-GPU selftest] createBuffer fallo (err={})", bErr.get(0));
            if (bufIn != 0) clReleaseMemObject(bufIn);
            if (bufOut != 0) clReleaseMemObject(bufOut);
            clReleaseKernel(kern);
            clReleaseProgram(prog);
            return false;
        }

        boolean ok = false;
        long t0 = System.nanoTime();
        try {
            checkErr(clSetKernelArg1p(kern, 0, bufIn), "setArg0");
            checkErr(clSetKernelArg1p(kern, 1, bufOut), "setArg1");
            PointerBuffer gws = memCallocPointer(1);
            PointerBuffer lws = memCallocPointer(1);
            try {
                gws.put(0, 3);
                lws.put(0, 1);
                checkErr(clEnqueueNDRangeKernel(queue, kern, 1, (PointerBuffer) null, gws, lws,
                        (PointerBuffer) null, (PointerBuffer) null), "NDRange");
                checkErr(clFinish(queue), "finish");
                kernelLatencyUs.addNanos(t0, System.nanoTime());
                checkErr(clEnqueueReadBuffer(queue, bufOut, true, 0, out, (PointerBuffer) null, (PointerBuffer) null), "read");
            } finally {
                memFree(gws);
                memFree(lws);
            }

            java.nio.FloatBuffer fb = out.asFloatBuffer();
            ok = fb.get(0) == 8.0f && fb.get(1) == 9.0f && fb.get(2) == 10.0f;
        } catch (Exception e) {
            LOGGER.warn("[W-GPU selftest] exception: {}", e.getMessage());
            ok = false;
        } finally {
            clReleaseMemObject(bufIn);
            clReleaseMemObject(bufOut);
            clReleaseKernel(kern);
            clReleaseProgram(prog);
        }

        if (ok) {
            selfTestsPassed.incrementAndGet();
            LOGGER.info("[W-GPU selftest] PASS - roundtrip kernel OK sobre {}", deviceName);
        } else {
            LOGGER.error("[W-GPU selftest] FAIL - valores incorrectos");
        }
        return ok;
    }

    public boolean isAvailable() {
        return available.get();
    }

    // Accesores para drivers de kernels (G2+). Handles 0 = no disponible.
    public long context() {
        return context;
    }

    public long queue() {
        return queue;
    }

    /**
     * [DELTA] (2026-10-26) La cola de ESTE hilo productor (ver `COLA_HILO`). Con el flag apagado
     * (o sin device) devuelve la principal, asi que llamarla siempre es seguro.
     *
     * <p>La cola es in-order como la principal; lo unico que cambia es de quien es el backlog que
     * paga un `clFinish`.
     */
    public long colaHilo() {
        if (!COLA_HILO || queue == 0) {
            return queue;
        }
        Thread yo = Thread.currentThread();
        Long ya = colasHilo.get(yo);
        if (ya != null) {
            return ya;
        }
        podarColasDeHilosMuertos();
        IntBuffer qErr = BufferUtils.createIntBuffer(1);
        long q = clCreateCommandQueue(context, device, GpuPerfil.propiedadesCola(), qErr);
        if (q == 0 || qErr.get(0) != CL_SUCCESS) {
            if (!colaHiloAvisada) {
                colaHiloAvisada = true;
                LOGGER.warn("[W-GPU] cola por hilo fallo (err={}): se usa la principal",
                        qErr.get(0));
            }
            return queue;
        }
        Long antes = colasHilo.putIfAbsent(yo, q);
        if (antes != null) {
            clReleaseCommandQueue(q);      // otro hilo gano la carrera: no se filtra el handle
            return antes;
        }
        return q;
    }

    /**
     * [DELTA] (2026-10-28) La cola de DESCARGA de este hilo (ADR-0027 D1). Con el flag apagado (o
     * sin device) devuelve la cola del hilo: llamarla siempre es seguro y el camino es el de antes.
     */
    public long colaBajada() {
        if (queue == 0 || !DESCARGA_ASYNC) {
            return colaHilo();
        }
        Thread yo = Thread.currentThread();
        Long ya = colasBajada.get(yo);
        if (ya != null) {
            return ya;
        }
        podarColasDeHilosMuertos();
        IntBuffer qErr = BufferUtils.createIntBuffer(1);
        long q = clCreateCommandQueue(context, device, 0L, qErr);
        if (q == 0 || qErr.get(0) != CL_SUCCESS) {
            if (!bajadaAvisada) {
                bajadaAvisada = true;
                LOGGER.warn("[W-GPU] cola de descarga fallo (err={}): se usa la del hilo",
                        qErr.get(0));
            }
            return colaHilo();
        }
        Long antes = colasBajada.putIfAbsent(yo, q);
        if (antes != null) {
            clReleaseCommandQueue(q);      // otro hilo gano la carrera: no se filtra el handle
            return antes;
        }
        LOGGER.info("[W-GPU] cola de DESCARGA creada para {} (ADR-0027 D1)", yo.getName());
        return q;
    }

    /**
     * [DELTA] (2026-11-12) La cola de las menas: dedicada, por hilo, y SEPARADA de la del hilo para
     * que nuestra lectura bloqueante no espere el trabajo de otro subsistema. Si la creacion falla
     * se cae a la del hilo: peor, pero correcto. (o_-)
     */
    public long colaMenas() {
        if (queue == 0) {
            return colaHilo();
        }
        Thread yo = Thread.currentThread();
        Long ya = colasMenas.get(yo);
        if (ya != null) {
            return ya;
        }
        podarColasDeHilosMuertos();
        IntBuffer qErr = BufferUtils.createIntBuffer(1);
        long q = clCreateCommandQueue(context, device, 0L, qErr);
        if (q == 0 || qErr.get(0) != CL_SUCCESS) {
            if (!menasAvisada) {
                menasAvisada = true;
                LOGGER.warn("[W-GPU] cola de menas fallo (err={}): se usa la del hilo",
                        qErr.get(0));
            }
            return colaHilo();
        }
        Long antes = colasMenas.putIfAbsent(yo, q);
        if (antes != null) {
            clReleaseCommandQueue(q);      // otro hilo gano la carrera: no se filtra el handle
            return antes;
        }
        return q;
    }

    /** [DELTA] (2026-10-26) Suelta las colas de hilos terminados (rondas de un mundo descargado). */
    private void podarColasDeHilosMuertos() {
        for (var e : colasHilo.entrySet()) {
            if (!e.getKey().isAlive() && colasHilo.remove(e.getKey(), e.getValue())) {
                if (e.getValue() != 0) {
                    clReleaseCommandQueue(e.getValue());
                }
            }
        }
        for (var e : colasBajada.entrySet()) {
            if (!e.getKey().isAlive() && colasBajada.remove(e.getKey(), e.getValue())) {
                if (e.getValue() != 0) {
                    clReleaseCommandQueue(e.getValue());
                }
            }
        }
        // [DELTA] (2026-11-12) Y las de menas: una cola por hilo sin poda es una fuga nativa por
        // cada hilo de worldgen que muere (landmine 41, el mismo patron). (x_x)
        for (var e : colasMenas.entrySet()) {
            if (!e.getKey().isAlive() && colasMenas.remove(e.getKey(), e.getValue())) {
                if (e.getValue() != 0) {
                    clReleaseCommandQueue(e.getValue());
                }
            }
        }
    }

    /** [DELTA] (2026-10-24) La cola de fondo (lazy; fallback a la principal si falla). */
    public synchronized long bgQueue() {
        if (bgQueue == 0 && queue != 0) {
            IntBuffer qErr = BufferUtils.createIntBuffer(1);
            long q = clCreateCommandQueue(context, device, GpuPerfil.propiedadesCola(), qErr);
            if (q != 0 && qErr.get(0) == CL_SUCCESS) {
                bgQueue = q;
            } else if (!bgAvisado) {
                bgAvisado = true;
                LOGGER.warn("[W-GPU] bgQueue fallo (err={}): fondo en la cola principal",
                        qErr.get(0));
            }
        }
        return bgQueue != 0 ? bgQueue : queue;
    }

    /**
     * Recrea la command queue tras err=-36 (CL_INVALID_COMMAND_QUEUE).
     * Observado en driver NVIDIA: un clBuildProgram de programa gigante (53MB
     * binario, ~17 min) puede dejar la queue en estado invalido. Recreacion
     * in-place; el contexto y el dispositivo se conservan.
     */
    public synchronized boolean recreateQueueIfBroken() {
        try {
            if (queue != 0) {
                IntBuffer probe = BufferUtils.createIntBuffer(1);
                int err = clFinish(queue);
                if (err != -36) return true; // viva (u otro error, no tocar aqui)
                clReleaseCommandQueue(queue);
                queue = 0;
            }
            // [DELTA] (2026-10-24) La de fondo muere con la principal (mismo driver, mismo
            // sintoma): se suelta y se recrea lazy al pedirla.
            if (bgQueue != 0) {
                try {
                    clReleaseCommandQueue(bgQueue);
                } catch (Throwable ignore) {
                }
                bgQueue = 0;
            }
            // [DELTA] (2026-10-26) Las colas por hilo mueren con la principal (mismo driver,
            // mismo sintoma que la de fondo): se sueltan y se recrean lazy al pedirlas.
            for (Long q : colasHilo.values()) {
                if (q != null && q != 0) {
                    try {
                        clReleaseCommandQueue(q);
                    } catch (Throwable ignore) {
                    }
                }
            }
            colasHilo.clear();
            IntBuffer qErr = BufferUtils.createIntBuffer(1);
            long q = clCreateCommandQueue(context, device, GpuPerfil.propiedadesCola(), qErr);
            if (q != 0 && qErr.get(0) == CL_SUCCESS) {
                queue = q;
                LOGGER.warn("[W-GPU] command queue RECREADA tras err=-36");
                return true;
            }
            LOGGER.error("[W-GPU] recreacion de queue fallo (err={})", qErr.get(0));
            return false;
        } catch (Throwable t) {
            LOGGER.error("[W-GPU] recreateQueueIfBroken fallo: {}", t.toString());
            return false;
        }
    }

    public long device() {        return device;
    }

    void logBuildError(long prog, int err) {
        // [DELTA] (2026-10-26) EL LOG SE PIDe EN DOS PASOS. Antes se reservaban 64 KB fijos y, si el
        // log era mayor (medido: 1083 errores del compilador), `clGetProgramBuildInfo` devuelve
        // CL_INVALID_VALUE y el mensaje salia VACIO: `build fallo (err=-11): ` sin una sola linea.
        // Sin los errores, un fallo de compilacion es indiagnosticable. (￣ε￣＠)
        long tam = 0L;
        try {
            PointerBuffer req = memCallocPointer(1);
            try {
                int e = clGetProgramBuildInfo(prog, device, CL_PROGRAM_BUILD_LOG,
                        (ByteBuffer) null, req);
                if (e != CL_SUCCESS) {
                    req.put(0, 0L);
                }
                tam = req.get(0);
            } finally {
                memFree(req);
            }
        } catch (Throwable t) {
            tam = 65536L;
        }
        int cap = (int) Math.max(1024L, Math.min(tam + 1L, 4L * 1024L * 1024L));
        ByteBuffer log = BufferUtils.createByteBuffer(cap);
        PointerBuffer ret = memCallocPointer(1);
        try {
            clGetProgramBuildInfo(prog, device, CL_PROGRAM_BUILD_LOG, log, ret);
            int n = (int) Math.min(ret.get(0), cap);
            byte[] lb = new byte[n];
            log.position(0);
            log.get(lb);
            String texto = new String(lb).trim();
            if (texto.length() > 8000) {
                LOGGER.warn("[W-GPU] build fallo (err={}) [{} bytes, primeras 8k]:\n{}", err,
                        texto.length(), texto.substring(0, 8000));
            } else {
                LOGGER.warn("[W-GPU] build fallo (err={}): {}", err, texto);
            }
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU] build fallo (err={}) y log ilegible ({} bytes pedidos): {}",
                    err, tam, t.toString());
        } finally {
            memFree(ret);
        }
    }

    /** [DELTA] (2026-10-23) Datos de plataforma: los usa la lista negra y el mensaje explicito. */
    public String nombreDispositivo() {
        return deviceName;
    }

    public String vendorDispositivo() {
        return deviceVendor;
    }

    public String versionDispositivo() {
        return deviceVersion;
    }

    public String versionDriver() {
        return driverVersion;
    }

    public String describe() {
        if (!available.get()) {
            return "GPU: INACTIVA (Tier 2 CPU FastNoise activo)";
        }
        return String.format("GPU: %s (%s) CUs=%d clock=%dMHz fp64=%s selftests=%d/%d",
                deviceName, deviceVendor, computeUnits, maxClockMHz, fp64,
                selfTestsPassed.get(), selfTestsRun.get());
    }

    // ---------- helpers ----------

    private void checkErr(int err, String what) {
        if (err != CL_SUCCESS) {
            throw new IllegalStateException("OpenCL " + what + " fallo con err=" + err);
        }
    }

    private String queryInfoString(long dev, int param) {
        ByteBuffer buf = BufferUtils.createByteBuffer(4096);
        PointerBuffer ret = memCallocPointer(1);
        int err;
        try {
            err = clGetDeviceInfo(dev, param, buf, ret);
        } catch (Throwable t) {
            memFree(ret);
            return "?";
        }
        if (err != CL_SUCCESS || ret.get(0) <= 0) {
            memFree(ret);
            return "?";
        }
        int n = (int) Math.min(ret.get(0), 4096);
        memFree(ret);
        byte[] arr = new byte[n];
        buf.get(arr);
        int len = 0;
        while (len < arr.length && arr[len] != 0) len++;
        return new String(arr, 0, len);
    }

    private void cleanupContext() {
        if (context != 0) {
            clReleaseContext(context);
            context = 0;
        }
    }

    /**
     * [DELTA] (2026-10-26) CIERRE ORDENADO ANTES DE `Runtime.halt`.
     *
     * <p>POR QUE: el harness sale con `Runtime.halt(0)` (correcto: evita el deadlock de los
     * shutdown hooks con el render thread). Pero `halt` termina en `ExitProcess`, que SI ejecuta
     * los `DllMain(PROCESS_DETACH)` de las DLLs cargadas. Con el contexto OpenCL vivo y colas sin
     * `clFinish`, el detach del driver revienta y el proceso muere con
     * `STATUS_STACK_BUFFER_OVERRUN` (0xC0000409) DESPUES de "Benchmark complete" => el harness ve
     * exit=1 y TIRA una corrida que tenia sus datos. Medido en `reloj1`.
     *
     * <p>Aqui se vacian las colas y se libera el contexto en orden, con todo guardado: si algo
     * falla, se avisa y se sigue (nunca debe impedir la salida). (￣ε￣＠)
     */
    public static synchronized void cerrarParaSalida() {
        if (instance == null || instance.context == 0) {
            return;
        }
        try {
            if (instance.queue != 0) {
                clFinish(instance.queue);
            }
            for (Long q : instance.colasHilo.values()) {
                if (q != null && q != 0) {
                    clFinish(q);
                }
            }
            if (instance.bgQueue != 0) {
                clFinish(instance.bgQueue);
            }
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU] clFinish en la salida fallo: {}", t.toString());
        }
        try {
            for (Long q : instance.colasHilo.values()) {
                if (q != null && q != 0) {
                    clReleaseCommandQueue(q);
                }
            }
            instance.colasHilo.clear();
            if (instance.bgQueue != 0) {
                clReleaseCommandQueue(instance.bgQueue);
                instance.bgQueue = 0;
            }
            if (instance.queue != 0) {
                clReleaseCommandQueue(instance.queue);
                instance.queue = 0;
            }
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU] liberar colas en la salida fallo: {}", t.toString());
        }
        try {
            instance.cleanupContext();
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU] liberar contexto en la salida fallo: {}", t.toString());
        }
        LOGGER.info("[W-GPU] contexto OpenCL cerrado en orden antes de la salida");
    }
}
