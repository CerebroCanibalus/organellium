// [DELTA] (2026-10-28) - Module: neoforge
//
// B1 DEL PLAN: DRIVER DEL KERNEL DE ARBOLES.
//
// Un despacho por LOTE de arboles. La unidad es el ARBOL, no el bloque: un arbol es una funcion pura
// de (semilla, base, tipo), asi que cada work-item es independiente (L14: la concurrencia se compra
// en unidades de trabajo, no en hilos).
//
// COSTE POR LLAMADA (G37). G36 midio que el arbol NO paga todavia: se ahorran 3,0 ms/chunk de CPU y
// se pagan 2,9 ms/chunk. La cuenta por despacho delataba el motivo: por CADA lote se creaban 4
// buffers, se creaba el kernel, se encolaba, se esperaba y se leian 3 buffers. Con 728 despachos,
// crear/liberar buffers es una llamada al driver cada uno. Aqui:
//
//   - buffers PERSISTENTES por hilo (crecen por duplicacion, se reutilizan siempre),
//   - kernel creado UNA vez,
//   - despacho INLINE en el hilo que llama: la cola es DEDICADA, asi que no hay estado compartido
//     que serializar y el salto al despachador solo metia inversion de prioridad (los arboles iban
//     con PRIO_ESQUELETO y esperaban detras del coral, que va con PRIO_CUADRO).
//
// Contrato con el llamador: devuelve `null` si el device no esta, si la compilacion falla o si el
// despacho se cuelga. NUNCA tira: el mundo tiene que seguir generandose por la via CPU. El fallback
// no es un extra, es el contrato (compatibilidad con mods y sin-GPU).
//
// La puerta es `difs=0` contra `ArbolGenerador` (el oraculo CPU), igual que EstructurasLcg. NO se
// compara contra vanilla: el arbol es nuestro. (^o^)
package team.visceral.organellium.worldgen.features;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.system.MemoryUtil.memCallocPointer;
import static org.lwjgl.system.MemoryUtil.memFree;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

public final class ArbolesGpu {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Arboles");

    private static final String RECURSO = "/assets/organellium/gpu/arboles.cl";

    /** 21 ints por arbol (ver cabecera del .cl). (o_-) */
    public static final int PASO_PARAMS = 21;

    /** 5 ints por bloque escrito (x, y, z, estado, dueno). (mu_mu) */
    private static final int PASO_BLOQUE = 5;

    /**
     * Bloques maximos por arbol. Configurable: una jungla con lianas pasa de 300.
     *
     * <p>NO se trunca: si un arbol lo supera, el kernel lo marca y la CPU lo RECALCULA con el
     * oraculo. Un arbol a medias es peor que un arbol lento. (mu_mu)</p>
     */
    public static final int MAX_POR_ARBOL =
            Math.max(64, Integer.getInteger("organellium.arboles.maxPorArbol", 512));

    /**
     * Techo del buffer de salida, en ints. NO es un limite de calidad: si un lote lo pide mayor, se
     * PARTE en sub-lotes. Un buffer de VRAM sin techo es una fuga esperando al primer chunk raro.
     * (o_-)
     */
    private static final int CAP_SALIDA_INTS =
            Math.max(4096, Integer.getInteger("organellium.arboles.capSalidaInts", 2_000_000));

    /** Arboles maximos por sub-lote (derivado del techo de VRAM, no un numero magico). (x_x) */
    private static final int MAX_LOTE = Math.max(1, CAP_SALIDA_INTS / (PASO_BLOQUE * MAX_POR_ARBOL));

    private static volatile long programa;
    private static volatile boolean compilacionFallida;
    private static volatile String motivoFallo;

    /**
     * COLA PROPIA para los arboles (L20, corolario 3: la cola es un recurso COMPARTIDO).
     *
     * <p>Medido en G34: 728 despachos de arboles dentro de FEATURES costaban **+5,2 ms cada uno**
     * porque `clFinish` esperaba TODA la cola, incluida la produccion de celdas del coral. Con una
     * cola dedicada, `clFinish` espera solo lo nuestro. (x_x)</p>
     */
    private static final AtomicLong despachos = new AtomicLong();

    /**
     * SONDA CON NOMBRE PROPIO: milisegundos que el hilo de fase pasa esperando a la GPU en los
     * arboles (encolar + finish + lecturas). Es el numero que dice si el coste por llamada bajo.
     * Va fuera de cualquier `if` de otra bandera. (o_-)
     */
    private static final AtomicLong esperaNs = new AtomicLong();

    /** SONDA: coste de ENCOLAR en el hilo de fase (params + args + enqueue). Debe ser microsegundos. */
    private static final AtomicLong encolarNs = new AtomicLong();

    private ArbolesGpu() {
    }

    /** Una peticion: todo lo que la CPU sabe de un arbol antes de dibujarlo. (mu_mu) */
    public record Peticion(long semilla, int x, int y, int z, ArbolGenerador.Tipo tipo,
                           int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
    }

    /**
     * ESPACIO DE TRABAJO POR HILO: buffers + kernel + buffers de host, creados una vez.
     *
     * <p>Por HILO y no por device porque dos hilos no pueden compartir el mismo buffer de salida sin
     * pisarse: cada uno escribe y lee el suyo. Los buffers del device se pueden compartir, pero el
     * host no, y el batching es por chunk, asi que no hay nada que ganar compartiendolos. (mu_mu)</p>
     */
    private static final class Taller {
        long paraDevice = -1;
        long kernel;
        long bufParams;
        long bufSalida;
        long bufMetas;
        int capParams;
        int capSalida;
        int capMetas;
        ByteBuffer hostParams;
        ByteBuffer hostSalida;
        ByteBuffer hostMetas;
        /** Los args que apuntan a buffers estables se fijan UNA vez; solo n y maxTotal cambian. */
        boolean argsListos;
        PointerBuffer gws;
        final IntBuffer err = BufferUtils.createIntBuffer(1);
    }

    private static final ThreadLocal<Taller> TALLER = ThreadLocal.withInitial(Taller::new);

    public static boolean disponible() {
        return !compilacionFallida;
    }

    public static String motivoFallo() {
        return motivoFallo;
    }

    public static long despachos() {
        return despachos.get();
    }

    /** Milisegundos acumulados esperando a la GPU dentro del hilo de fase. (o_-) */
    public static long esperaMs() {
        return esperaNs.get() / 1_000_000L;
    }

    /** Milisegundos acumulados ENCOLANDO en el hilo de fase. Debe ser microsegundos por lote. (o_-) */
    public static long encolarMs() {
        return encolarNs.get() / 1_000_000L;
    }

    /**
     * Genera un lote. Devuelve una lista por arbol (vacia si el arbol no escribio nada) o `null` si
     * no hay device / fallo la compilacion. (^o^)
     */
    public static List<List<ArbolGenerador.Bloque>> producirDirecto(List<Peticion> peticiones) {
        if (peticiones == null || peticiones.isEmpty()) {
            return List.of();
        }
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (dev == null || !dev.isAvailable()) {
            return null;
        }
        // INLINE: cola por hilo y buffers del hilo, asi que no hay nada que serializar ni a quien
        // despertar. `encolar` + `recoger` es el mismo camino que usa la fase, solo que sin ventana.
        if (peticiones.size() <= MAX_LOTE) {
            return recoger(encolar(peticiones));
        }
        List<List<ArbolGenerador.Bloque>> todo = new ArrayList<>(peticiones.size());
        for (int i = 0; i < peticiones.size(); i += MAX_LOTE) {
            List<ArbolesGpu.Peticion> trozo =
                    peticiones.subList(i, Math.min(peticiones.size(), i + MAX_LOTE));
            List<List<ArbolGenerador.Bloque>> parte = recoger(encolar(trozo));
            if (parte == null) {
                return null;
            }
            todo.addAll(parte);
        }
        return todo;
    }

    /**
     * Igual que `producirDirecto` pero el despacho y las DOS esperas (finish + lecturas) se van al
     * HILO DE COPIA. El que llama no bloquea: recoge cuando cierra su ventana.
     *
     * <p>Solo tiene sentido si entre pedir y recoger hay trabajo de CPU (L20, corolario 1). Para los
     * arboles la ventana la abre la PREDICCION: se pide al empezar `applyBiomeDecoration` y se recoge
     * al terminar `generateFeatures`, con la fase entera (~8,6 ms) por delante de una espera de
     * 4,13 ms. (^o^)</p>
     */
    public static java.util.concurrent.CompletableFuture<List<List<ArbolGenerador.Bloque>>> producirAsync(
            List<Peticion> peticiones) {
        if (peticiones == null || peticiones.isEmpty()) {
            return java.util.concurrent.CompletableFuture.completedFuture(List.of());
        }
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (dev == null || !dev.isAvailable()) {
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }
        return team.visceral.organellium.worldgen.gpu.HiloCopia.ejecutar("arboles",
                () -> producirDirecto(peticiones));
    }

    /**
     * UN DESPACHO EN DOS TIEMPOS: `encolar` en el HEAD de la fase, `recoger` al RETURN.
     *
     * <p>Esto es L20 al pie de la letra y ademas quita el salto de hilo. Medido en G41/G42: el hilo de
     * copia tardaba **2,87 ms en ARRANCAR** (con la prioridad ya subida) y esa latencia caia entera
     * dentro de la ventana. Encolando en el propio hilo de fase no hay a quien despertar: el kernel
     * esta en el device desde el primer milisegundo de la fase. (^o^)</p>
     */
    public static final class Trabajo {
        final Taller taller;
        final List<Peticion> peticiones;
        final long cola;
        final int n;
        final int maxTotal;

        Trabajo(Taller taller, List<Peticion> peticiones, long cola, int n, int maxTotal) {
            this.taller = taller;
            this.peticiones = peticiones;
            this.cola = cola;
            this.n = n;
            this.maxTotal = maxTotal;
        }
    }

    /** Encola el lote SIN esperar. Devuelve el trabajo pendiente o `null` si no hay GPU. (o_-) */
    public static Trabajo encolar(List<Peticion> peticiones) {
        if (peticiones == null || peticiones.isEmpty()) {
            return null;
        }
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (dev == null || !dev.isAvailable()) {
            return null;
        }
        long prog = programa(dev);
        if (prog == 0) {
            return null;
        }
        int n = peticiones.size();
        int maxTotal = n * MAX_POR_ARBOL;

        // COLA POR HILO: cada worker de worldgen tiene la suya, asi que una espera no paga el trabajo
        // de otro (el problema de G34). (x_x)
        long cola = dev.colaHilo();
        Taller t = taller(dev, prog, n, maxTotal);
        if (t == null) {
            return null;
        }

        // 1) PARAMS: se escriben en el buffer de host de siempre y viajan con un write bloqueante.
        ByteBuffer hp = t.hostParams;
        hp.clear();
        IntBuffer pv = hp.asIntBuffer();
        for (Peticion p : peticiones) {
            pv.put((int) (p.semilla() >>> 32));
            pv.put((int) p.semilla());
            pv.put(p.x());
            pv.put(p.y());
            pv.put(p.z());
            pv.put(p.tipo().alturaMin());
            pv.put(p.tipo().alturaMax());
            pv.put(p.tipo().radioCopa());
            pv.put(p.tipo().copaDesde());
            pv.put(p.tipo().estadoTronco());
            pv.put(p.tipo().estadoHoja());
            pv.put(p.minX());
            pv.put(p.minY());
            pv.put(p.minZ());
            pv.put(p.maxX());
            pv.put(p.maxY());
            pv.put(p.maxZ());
            // [DELTA] (2026-11-07) `p[17]` era "reservado": ahora lleva el MODO DE FORMA (ver
            // `ArbolGenerador.FORMA_LOCA` y `arboles.cl`). Sin esto el kernel y el oraculo
            // discreparian y `difs=0` se rompe. (x_x)
            pv.put(ArbolGenerador.FORMA_LOCA ? 1 : 0);
            // [DELTA] (2026-11-11) PORT DE LA COPA DE VANILLA: alto de la copa (oliageHeight) y
            // que planificador se reproduce (BLOB / SPRUCE / PINE). Sin esto el kernel no puede
            // clonar la forma y difs=0 se rompe. (x_x)
            pv.put(p.tipo().copaAltura());
            pv.put(p.tipo().forma());
            pv.put(p.tipo().copaOffset());
        }
        hp.limit(n * PASO_PARAMS * 4);
        hp.position(0);

        // 2) CONTADOR a cero: el contenido de un buffer es INDEFINIDO entre despachos (landmine 34),
        // asi que se resetea siempre, sin fiarse del estado anterior. (x_x)
        ByteBuffer hm = t.hostMetas;
        hm.clear();
        hm.limit(16);
        IntBuffer mv = hm.asIntBuffer();
        mv.put(0, 0);
        mv.put(1, 0);
        mv.put(2, 0);
        mv.put(3, 0);

        long t0 = System.nanoTime();
        try {
            // NO BLOQUEANTE: un write bloqueante en cola in-order espera a que el device procese el
            // comando, y medido en G43 son **2,80 ms por lote** (2025 ms en 722). El buffer del host
            // no se toca hasta el siguiente `encolar` de ESTE hilo, que ocurre despues de `recoger`,
            // y esa lectura bloqueante implica que el write ya se consumio. (^o^)
            int e = clEnqueueWriteBuffer(cola, t.bufParams, false, 0L, hp,
                    (PointerBuffer) null, (PointerBuffer) null);
            if (e != CL_SUCCESS) {
                fallar("write params", e);
                return null;
            }
            e = clEnqueueWriteBuffer(cola, t.bufMetas, false, 0L, hm,
                    (PointerBuffer) null, (PointerBuffer) null);
            if (e != CL_SUCCESS) {
                fallar("write contador", e);
                return null;
            }

            // ARGS ESTABLES: los que apuntan a buffers del taller se fijan UNA vez (y se vuelven a
            // fijar si el taller crece). Solo `n` y `maxTotal` cambian por despacho. (o_-)
            if (!t.argsListos) {
                clSetKernelArg1p(t.kernel, 0, t.bufParams);
                clSetKernelArg1p(t.kernel, 2, t.bufSalida);
                clSetKernelArg1p(t.kernel, 3, t.bufMetas);
                clSetKernelArg1i(t.kernel, 5, MAX_POR_ARBOL);
                t.argsListos = true;
            }
            clSetKernelArg1i(t.kernel, 1, n);
            clSetKernelArg1i(t.kernel, 4, maxTotal);

            t.gws.put(0, n);
            e = clEnqueueNDRangeKernel(cola, t.kernel, 1, (PointerBuffer) null, t.gws,
                    (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
            if (e != CL_SUCCESS) {
                fallar("NDRange", e);
                return null;
            }
            // AQUI SE ACABA `encolar`: el kernel esta ENCOLADO y el device lo correra cuando pueda.
            // De aqui al RETURN de la fase hay ~8 ms de trabajo de CPU en los que cabe. (^o^)
            return new Trabajo(t, peticiones, cola, n, maxTotal);
        } finally {
            encolarNs.addAndGet(System.nanoTime() - t0);
        }
    }

    /**
     * Recoge el lote. La PRIMERA lectura bloqueante ya espera al kernel (la cola es IN-ORDER, ver
     * `propiedadesCola`), asi que no hace falta `clFinish`: era un viaje host<->device entero de mas
     * por despacho y son 732. Si el kernel termino durante la fase, esto es solo copia. (o_-)
     */
    public static List<List<ArbolGenerador.Bloque>> recoger(Trabajo w) {
        if (w == null) {
            return null;
        }
        Taller t = w.taller;
        long cola = w.cola;
        int n = w.n;
        int maxTotal = w.maxTotal;
        List<Peticion> peticiones = w.peticiones;
        long t0 = System.nanoTime();
        try {
            int e;
            // 3) UNA lectura para el contador global Y los contadores por arbol: van en el MISMO
            // buffer de metas, asi que antes eran dos comandos y ahora es uno. (o_-)
            ByteBuffer metasLeidas = t.hostMetas;
            metasLeidas.clear();
            metasLeidas.limit((n + 4) * 4);
            e = clEnqueueReadBuffer(cola, t.bufMetas, true, 0L, metasLeidas,
                    (PointerBuffer) null, (PointerBuffer) null);
            if (e != CL_SUCCESS) {
                fallar("read metas", e);
                return null;
            }
            IntBuffer metas = metasLeidas.asIntBuffer();
            int escritos = Math.min(metas.get(0), maxTotal);
            int desbordes = metas.get(1);
            if (desbordes > 0) {
                LOGGER.warn("[arboles] {} bloques descartados por desborde del buffer", desbordes);
            }

            ByteBuffer datos = t.hostSalida;
            datos.clear();
            if (escritos > 0) {
                datos.limit(escritos * PASO_BLOQUE * 4);
                e = clEnqueueReadBuffer(cola, t.bufSalida, true, 0L, datos,
                        (PointerBuffer) null, (PointerBuffer) null);
                if (e != CL_SUCCESS) {
                    fallar("read salida", e);
                    return null;
                }
            }
            IntBuffer crudos = datos.asIntBuffer();

            // 4) CUENTAS POR ARBOL: ya vienen en `metas` (indice 4 + i). Dice quien desbordo; no se
            // recorta nunca en silencio. (mu_mu)

            // El DUENO viene del kernel: se agrupa directo, sin recorrer las peticiones por bloque.
            List<List<ArbolGenerador.Bloque>> salida = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                salida.add(new ArrayList<>(64));
            }
            for (int k = 0; k < escritos; k++) {
                int base = k * PASO_BLOQUE;
                int dueno = crudos.get(base + 4);
                if (dueno >= 0 && dueno < n) {
                    salida.get(dueno).add(new ArbolGenerador.Bloque(
                            ArbolGenerador.empaquetar(crudos.get(base), crudos.get(base + 1),
                                    crudos.get(base + 2)),
                            crudos.get(base + 3)));
                }
            }

            // ARBOLES QUE DESBORDARON: se recalculan en CPU. Nunca se trunca en silencio.
            {
                int recalculados = 0;
                for (int i = 0; i < n; i++) {
                    if (metas.get(i + 4) > MAX_POR_ARBOL) {
                        ArbolesGpu.Peticion p = peticiones.get(i);
                        ArbolGenerador.Salida cpu = ArbolGenerador.generar(p.semilla(), p.x(), p.y(),
                                p.z(), p.tipo(), p.minX(), p.minY(), p.minZ(), p.maxX(), p.maxY(),
                                p.maxZ());
                        salida.set(i, cpu.bloques());
                        recalculados++;
                    }
                }
                if (recalculados > 0) {
                    LOGGER.info("[arboles] {} arboles recalculados en CPU por pasar de {} bloques",
                            recalculados, MAX_POR_ARBOL);
                }
            }

            despachos.incrementAndGet();
            return salida;
        } finally {
            esperaNs.addAndGet(System.nanoTime() - t0);
        }
    }

    // ------------------------------------------------------------------
    // Espacio de trabajo persistente
    // ------------------------------------------------------------------

    /**
     * Devuelve el taller del hilo con la capacidad suficiente. Crea lo que falte y NUNCA recrea lo
     * que ya vale: ahi estaba el coste por llamada de G36. (^o^)
     */
    private static Taller taller(OrganelliumGpuDevice dev, long prog, int n, int maxTotal) {
        Taller t = TALLER.get();
        if (t.paraDevice != dev.device()) {
            liberar(t);
            t.paraDevice = dev.device();
        }
        if (t.kernel == 0) {
            t.err.clear();
            long k = clCreateKernel(prog, "arboles", t.err);
            if (k == 0 || t.err.get(0) != CL_SUCCESS) {
                fallar("createKernel", t.err.get(0));
                return null;
            }
            t.kernel = k;
        }
        if (t.gws == null) {
            t.gws = memCallocPointer(1);
        }
        long ctx = dev.context();

        int necesitoParams = n * PASO_PARAMS;
        if (necesitoParams > t.capParams) {
            int nueva = Math.max(necesitoParams, t.capParams * 2);
            if (t.bufParams != 0) {
                clReleaseMemObject(t.bufParams);
            }
            t.err.clear();
            t.bufParams = clCreateBuffer(ctx, (long) CL_MEM_READ_ONLY, (long) nueva * 4L, t.err);
            if (t.bufParams == 0 || t.err.get(0) != CL_SUCCESS) {
                t.bufParams = 0;
                fallar("createBuffer params", t.err.get(0));
                return null;
            }
            t.capParams = nueva;
            t.hostParams = BufferUtils.createByteBuffer(nueva * 4);
            t.argsListos = false;
        }

        if (maxTotal > t.capSalida) {
            int nueva = Math.max(maxTotal, t.capSalida * 2);
            if (t.bufSalida != 0) {
                clReleaseMemObject(t.bufSalida);
            }
            t.err.clear();
            t.bufSalida = clCreateBuffer(ctx, (long) CL_MEM_WRITE_ONLY,
                    (long) nueva * PASO_BLOQUE * 4L, t.err);
            if (t.bufSalida == 0 || t.err.get(0) != CL_SUCCESS) {
                t.bufSalida = 0;
                fallar("createBuffer salida", t.err.get(0));
                return null;
            }
            t.capSalida = nueva;
            t.hostSalida = BufferUtils.createByteBuffer(nueva * PASO_BLOQUE * 4);
            t.argsListos = false;
        }

        // METAS: contador global (4 ints) + contador por arbol, en UN buffer. Antes eran dos y por
        // tanto dos lecturas por despacho; con 723 despachos, un comando menos por despacho cuenta.
        if (n > t.capMetas) {
            int nueva = Math.max(n, t.capMetas * 2);
            if (t.bufMetas != 0) {
                clReleaseMemObject(t.bufMetas);
            }
            t.err.clear();
            t.bufMetas = clCreateBuffer(ctx, (long) CL_MEM_READ_WRITE, (long) (nueva + 4) * 4L, t.err);
            if (t.bufMetas == 0 || t.err.get(0) != CL_SUCCESS) {
                t.bufMetas = 0;
                fallar("createBuffer metas", t.err.get(0));
                return null;
            }
            t.capMetas = nueva;
            t.hostMetas = BufferUtils.createByteBuffer((nueva + 4) * 4);
            t.argsListos = false;
        }
        return t;
    }

    private static void liberar(Taller t) {
        if (t.kernel != 0) {
            clReleaseKernel(t.kernel);
            t.kernel = 0;
        }
        if (t.bufParams != 0) {
            clReleaseMemObject(t.bufParams);
            t.bufParams = 0;
        }
        if (t.bufSalida != 0) {
            clReleaseMemObject(t.bufSalida);
            t.bufSalida = 0;
        }
        if (t.bufMetas != 0) {
            clReleaseMemObject(t.bufMetas);
            t.bufMetas = 0;
        }
        t.capParams = 0;
        t.capSalida = 0;
        t.capMetas = 0;
        t.argsListos = false;
    }

    private static void fallar(String donde, int codigo) {
        LOGGER.warn("[arboles] fallo en {} (CL={})", donde, codigo);
    }

    /** Compila el programa una vez. Devuelve 0 si no se puede. (x_x) */
    private static long programa(OrganelliumGpuDevice dev) {
        if (programa != 0) {
            return programa;
        }
        if (compilacionFallida) {
            return 0;
        }
        synchronized (ArbolesGpu.class) {
            if (programa != 0) {
                return programa;
            }
            if (compilacionFallida) {
                return 0;
            }
            try (var in = ArbolesGpu.class.getResourceAsStream(RECURSO)) {
                if (in == null) {
                    compilacionFallida = true;
                    motivoFallo = "recurso " + RECURSO + " ausente";
                    return 0;
                }
                String fuente = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                IntBuffer err = BufferUtils.createIntBuffer(1);
                long prog = clCreateProgramWithSource(dev.context(), fuente, err);
                if (prog == 0 || err.get(0) != CL_SUCCESS) {
                    compilacionFallida = true;
                    motivoFallo = "createProgram CL=" + err.get(0);
                    return 0;
                }
                PointerBuffer devBuf = memCallocPointer(1);
                devBuf.put(0, dev.device());
                int e;
                try {
                    e = clBuildProgram(prog, devBuf, "", null, 0);
                } finally {
                    memFree(devBuf);
                }
                if (e != CL_SUCCESS) {
                    String log = logDe(dev, prog);
                    compilacionFallida = true;
                    motivoFallo = "build CL=" + e + " :: " + log;
                    LOGGER.error("[arboles] no compila: {}", motivoFallo);
                    clReleaseProgram(prog);
                    return 0;
                }
                programa = prog;
                LOGGER.info("[arboles] kernel compilado OK en {}", dev.nombreDispositivo());
                return prog;
            } catch (Throwable t) {
                compilacionFallida = true;
                motivoFallo = t.toString();
                return 0;
            }
        }
    }

    /** El log del compilador en DOS PASOS (con buffer fijo un log grande sale VACIO). (x_x) */
    private static String logDe(OrganelliumGpuDevice dev, long prog) {
        try {
            PointerBuffer req = memCallocPointer(1);
            long tam;
            try {
                int e = clGetProgramBuildInfo(prog, dev.device(), CL_PROGRAM_BUILD_LOG,
                        (ByteBuffer) null, req);
                tam = (e == CL_SUCCESS) ? req.get(0) : 0L;
            } finally {
                memFree(req);
            }
            if (tam <= 0) {
                return "(sin log)";
            }
            ByteBuffer buf = BufferUtils.createByteBuffer((int) Math.min(tam + 1L, 4L * 1024L * 1024L));
            PointerBuffer ign = memCallocPointer(1);
            int e;
            try {
                e = clGetProgramBuildInfo(prog, dev.device(), CL_PROGRAM_BUILD_LOG, buf, ign);
            } finally {
                memFree(ign);
            }
            if (e != CL_SUCCESS) {
                return "(log ilegible CL=" + e + ")";
            }
            int fin = 0;
            while (fin < buf.capacity() && buf.get(fin) != 0) {
                fin++;
            }
            return new String(buf.array(), 0, fin, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return "(log fallo: " + t + ")";
        }
    }
}
