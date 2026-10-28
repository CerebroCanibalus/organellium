// [DELTA] (2026-10-28) CARVERS/G1 - HOST con RECURSOS POR HILO (landmine 19) y buffers reusados.
//
// Por que reescrito: medido el 28/10, el camino GPU daba ~59 ms POR DESPACHO. La casa ya tiene la
// ley (landmine 19): `cl_command_queue` y `cl_kernel` NO son thread-safe y hay que tenerlos POR
// HILO; y crear 6 buffers por chunk (uno de ellos de 131 KB) es pagar asignacion de driver 625
// veces. Aqui: cola `dev.colaHilo()`, kernel y buffers cacheados en un ThreadLocal que solo crece.
//
// Contrato intacto: `grafos(...)` devuelve, por chunk, el MISMO long[] que CarveGraph.posiciones.
// Si algo falla -> null y el llamador usa CPU (nunca geometria a medias). (o_O)
package team.visceral.organellium.worldgen.carver;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDispatcher;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.system.MemoryUtil.memCallocPointer;
import static org.lwjgl.system.MemoryUtil.memFree;

public final class CarveGpu {

    public static final String FLAG = "organellium.gpu.carvers";
    private static final String KERNEL = "/assets/organellium/gpu/carve.cl";

    /**
     * [DELTA] (2026-10-28) PRECISION: fp32 por defecto (REGLA del proyecto: la GPU va en fp32).
     * En Pascal (GTX 1060) fp64 es 1/32 de fp32: el kernel medido en fp64 costaba 1.396 us/chunk.
     * Marcha atras: {@code -Dorganellium.gpu.carvers.fp64=true} (paridad 1:1 con el oraculo).
     * Se LEE VIGENTE (landmine 18): los tests conmutan la precision en caliente. (o_-)
     */
    public static final String FLAG_FP64 = "organellium.gpu.carvers.fp64";

    /** true = fp32 (default). (mu_mu) */
    public static boolean fp32() {
        return !Boolean.getBoolean(FLAG_FP64);
    }

    /** Capacidad por chunk (un chunk tallado rara vez pasa de miles; desborde -> CPU). (mu_mu) */
    public static final int CAP = 16384;
    /** Tope del buffer plano de salida (8 M posiciones = 64 MB). Por encima, CPU. (o_-) */
    private static final int TOPE_TOTAL = 8_000_000;

    public static final AtomicLong LOTES = new AtomicLong();
    public static final AtomicLong CHUNKS = new AtomicLong();
    public static final AtomicLong CAIDAS = new AtomicLong();
    public static final AtomicLong DESBORDES = new AtomicLong();
    /** [DELTA] sonda de tramos (gate `organellium.gpu.carvers.tramos`): nanos por tramo. (o_-) */
    public static final boolean TRAMOS = Boolean.getBoolean("organellium.gpu.carvers.tramos");
    public static final AtomicLong NS_CAMINAR = new AtomicLong();
    public static final AtomicLong NS_DESPACHO = new AtomicLong();
    public static final AtomicLong NS_APLICAR = new AtomicLong();
    public static final AtomicLong NS_BUSCAR = new AtomicLong();
    public static final AtomicLong NS_SUBIDA = new AtomicLong();
    public static final AtomicLong NS_KERNEL = new AtomicLong();
    public static final AtomicLong NS_BAJADA = new AtomicLong();

    private static volatile long programaF32;
    private static volatile long programaF64;
    private static volatile boolean roto;

    /** Recursos POR HILO: cola, kernel y buffers. (landmine 19) (x_x) */
    private static final ThreadLocal<Recursos> RECURSOS = ThreadLocal.withInitial(Recursos::new);

    private CarveGpu() {
    }

    public static boolean encendido() {
        return Boolean.getBoolean(FLAG);
    }

    public static boolean disponible() {
        return encendido() && !roto && OrganelliumGpuDevice.get().isAvailable();
    }

    /** Ajusta el buffer a `bytes` (crece; nunca se encoge). (o_-) */
    private static long dimensionar(OrganelliumGpuDevice dev, long actual, long tam, long flags) {
        if (actual != 0 && tam <= Buf.tamano(actual)) {
            return actual;
        }
        if (actual != 0) {
            clReleaseMemObject(actual);
        }
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long nuevo = clCreateBuffer(dev.context(), flags, tam, err);
        if (nuevo == 0 || err.get(0) != CL_SUCCESS) {
            return 0;
        }
        Buf.anotar(nuevo, tam);
        return nuevo;
    }

    /** Tamano anotado por buffer (LWJGL no lo expone): mapa minimo. (o_-) */
    private static final class Buf {
        private static final java.util.Map<Long, Long> TAMANOS = new java.util.concurrent.ConcurrentHashMap<>();

        static void anotar(long id, long tam) {
            TAMANOS.put(id, tam);
        }

        static long tamano(long id) {
            Long t = TAMANOS.get(id);
            return t == null ? 0L : t;
        }
    }

    /** Recursos de un hilo de worldgen. (o_O) */
    private static final class Recursos {
        long cola;
        long kernel;
        boolean kernelFp32;
        long bufElip;
        long bufAnch;
        long bufChunkDe;
        long bufCoords;
        long bufOut;
        long bufCuenta;
        long bufOff;
        ByteBuffer hostElip;
        ByteBuffer hostAnch;
        ByteBuffer hostChunkDe;
        ByteBuffer hostCoords;
        ByteBuffer hostOut;
        ByteBuffer hostCuenta;
        ByteBuffer hostOff;
    }

    /**
     * [DELTA] (2026-10-28) DOS PASADAS INDEXADAS POR ELIPSOIDE (landmine 22).
     *
     * <p><b>ANTES</b>: `gws = nChunks` y el kernel recorria los elipsoides del chunk en un bucle
     * interno =&gt; con lote 1 el despacho tenia UN work-item (10,2 ms/chunk medidos, y con ello el
     * -21 % de tasa). <b>AHORA</b>: `gws = nElipsoides` y cada work-item procesa UN elipsoide.</p>
     *
     * <p><b>ORDEN = MASCARA</b>: la salida es un buffer PLANO con un rango por elipsoide asignado
     * en el orden global de elipsoides (pasada 0 cuenta, el host calcula el prefijo, pasada 1
     * escribe). Es exactamente el orden que producia el bucle por chunk (elipsoide, x, z, y
     * descendente), asi que la mascara no cambia. (^o^)</p>
     */
    public static long[][] grafos(double[] elipsoides, double[] anchuras, int[] rango, int[] coords,
                                  int minY, int genDepth) {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || roto) {
            return null;
        }
        int nChunks = coords.length / 2;
        if (nChunks == 0) {
            return new long[0][];
        }
        int nElip = elipsoides.length / CarveGraph.CAMPOS;
        if (nElip == 0) {
            return vacio(nChunks);
        }
        boolean fp32 = fp32();
        long prog = programa(dev, fp32);
        if (prog == 0) {
            return null;
        }
        if (anchuras.length == 0) {
            anchuras = new double[]{1.0}; // OpenCL no admite buffers de tamano 0 (o_-)
        }
        // El kernel indexado por elipsoide necesita saber a que centro pertenece cada uno.
        int[] chunkDe = new int[nElip];
        for (int c = 0; c < nChunks; c++) {
            int desde = Math.max(0, rango[2 * c]);
            int hasta = Math.min(nElip, rango[2 * c + 1]);
            for (int e = desde; e < hasta; e++) {
                chunkDe[e] = c;
            }
        }

        long t_despacho = TRAMOS ? System.nanoTime() : 0L;
        Recursos r = RECURSOS.get();
        try {
            if (r.cola == 0) {
                r.cola = dev.colaHilo();
            }
            // Recrear si cambia la PRECISION: el kernel esta compilado contra un tipo REAL
            // concreto y reusarlo con los buffers del otro seria leer basura (medido en el test).
            if (r.kernel != 0 && r.kernelFp32 != fp32) {
                clReleaseKernel(r.kernel);
                r.kernel = 0;
            }
            if (r.kernel == 0) {
                IntBuffer kErr = BufferUtils.createIntBuffer(1);
                long k = clCreateKernel(prog, "carve", kErr);
                if (k == 0 || kErr.get(0) != CL_SUCCESS) {
                    roto = true;
                    CAIDAS.incrementAndGet();
                    return null;
                }
                r.kernel = k;
                r.kernelFp32 = fp32;
            }

            // --- buffers (crecen, se reusan) ---
            long tamElip = (long) elipsoides.length * (fp32 ? 4L : 8L);
            long tamAnch = (long) anchuras.length * (fp32 ? 4L : 8L);
            long tamPorElip = (long) nElip * 4L;
            long tamCoords = (long) coords.length * 4L;
            r.bufElip = dimensionar(dev, r.bufElip, tamElip, (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR);
            r.bufAnch = dimensionar(dev, r.bufAnch, tamAnch, (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR);
            r.bufChunkDe = dimensionar(dev, r.bufChunkDe, tamPorElip, (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR);
            r.bufCoords = dimensionar(dev, r.bufCoords, tamCoords, (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR);
            r.bufCuenta = dimensionar(dev, r.bufCuenta, tamPorElip, (long) CL_MEM_READ_WRITE);
            r.bufOff = dimensionar(dev, r.bufOff, tamPorElip, (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR);
            r.bufOut = dimensionar(dev, r.bufOut, 8L, (long) CL_MEM_READ_WRITE);
            if (r.bufElip == 0 || r.bufAnch == 0 || r.bufChunkDe == 0 || r.bufCoords == 0
                    || r.bufCuenta == 0 || r.bufOff == 0 || r.bufOut == 0) {
                CAIDAS.incrementAndGet();
                return null;
            }

            long t_subida = TRAMOS ? System.nanoTime() : 0L;
            if (fp32) {
                r.hostElip = subirF(r.hostElip, aFloat(elipsoides), tamElip);
                r.hostAnch = subirF(r.hostAnch, aFloat(anchuras), tamAnch);
            } else {
                r.hostElip = subir(r.hostElip, elipsoides, tamElip);
                r.hostAnch = subir(r.hostAnch, anchuras, tamAnch);
            }
            r.hostChunkDe = subirInt(r.hostChunkDe, chunkDe, tamPorElip);
            r.hostCoords = subirInt(r.hostCoords, coords, tamCoords);
            if (clEnqueueWriteBuffer(r.cola, r.bufElip, false, 0, r.hostElip, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS
                    || clEnqueueWriteBuffer(r.cola, r.bufAnch, false, 0, r.hostAnch, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS
                    || clEnqueueWriteBuffer(r.cola, r.bufChunkDe, false, 0, r.hostChunkDe, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS
                    || clEnqueueWriteBuffer(r.cola, r.bufCoords, false, 0, r.hostCoords, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }
            if (TRAMOS) {
                NS_SUBIDA.addAndGet(System.nanoTime() - t_subida);
            }

            clSetKernelArg1p(r.kernel, 0, r.bufElip);
            clSetKernelArg1p(r.kernel, 1, r.bufAnch);
            clSetKernelArg1p(r.kernel, 2, r.bufChunkDe);
            clSetKernelArg1p(r.kernel, 3, r.bufCoords);
            clSetKernelArg1p(r.kernel, 4, r.bufOut);
            clSetKernelArg1p(r.kernel, 5, r.bufCuenta);
            clSetKernelArg1p(r.kernel, 6, r.bufOff);
            clSetKernelArg1i(r.kernel, 7, CAP);
            clSetKernelArg1i(r.kernel, 8, minY);
            clSetKernelArg1i(r.kernel, 9, genDepth);

            long t_kernel = TRAMOS ? System.nanoTime() : 0L;

            // ---------------- PASADA 0: contar (mismo codigo que la escritura) ----------------
            clSetKernelArg1i(r.kernel, 10, 0);
            if (!despachar(r, nElip)) {
                return null;
            }
            if (r.hostCuenta == null || r.hostCuenta.capacity() < tamPorElip) {
                r.hostCuenta = BufferUtils.createByteBuffer((int) tamPorElip);
            }
            if (clEnqueueReadBuffer(r.cola, r.bufCuenta, true, 0, r.hostCuenta, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }
            IntBuffer cuenta = r.hostCuenta.asIntBuffer();
            int[] cuentaArr = new int[nElip];
            int[] off = new int[nElip];
            int total = 0;
            for (int e = 0; e < nElip; e++) {
                int n = cuenta.get(e);
                if (n < 0 || n >= CAP) {
                    DESBORDES.incrementAndGet(); // un elipsoide truncado romperia la mascara: CPU
                    return null;
                }
                cuentaArr[e] = n;
                off[e] = total;
                total += n;
                if (total > TOPE_TOTAL) {
                    DESBORDES.incrementAndGet();
                    return null;
                }
            }
            if (total == 0) {
                LOTES.incrementAndGet();
                CHUNKS.addAndGet(nChunks);
                return vacio(nChunks);
            }

            // n por chunk y offset inicial (los elipsoides de un chunk son contiguos)
            int[] porChunk = new int[nChunks];
            int[] inicioChunk = new int[nChunks];
            for (int c = 0; c < nChunks; c++) {
                int desde = Math.max(0, rango[2 * c]);
                int hasta = Math.min(nElip, rango[2 * c + 1]);
                inicioChunk[c] = desde < nElip ? off[desde] : 0;
                int n = 0;
                for (int e = desde; e < hasta; e++) {
                    n += cuentaArr[e];
                }
                porChunk[c] = n;
            }

            // ---------------- PASADA 1: escribir en su rango ----------------
            long tamOut = (long) total * 8L;
            r.bufOut = dimensionar(dev, r.bufOut, tamOut, (long) CL_MEM_READ_WRITE);
            r.hostOff = subirInt(r.hostOff, off, tamPorElip);
            if (r.bufOut == 0
                    || clEnqueueWriteBuffer(r.cola, r.bufOff, false, 0, r.hostOff, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }
            clSetKernelArg1p(r.kernel, 4, r.bufOut);
            clSetKernelArg1i(r.kernel, 10, 1);
            if (!despachar(r, nElip)) {
                return null;
            }
            long t_bajada = TRAMOS ? System.nanoTime() : 0L;
            if (TRAMOS) {
                NS_KERNEL.addAndGet(t_bajada - t_kernel);
            }

            if (r.hostOut == null || r.hostOut.capacity() < tamOut) {
                r.hostOut = BufferUtils.createByteBuffer((int) tamOut);
            }
            if (clEnqueueReadBuffer(r.cola, r.bufOut, true, 0, r.hostOut, (PointerBuffer) null,
                    (PointerBuffer) null) != CL_SUCCESS) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }
            LongBuffer plano = r.hostOut.asLongBuffer();
            long[][] salida = new long[nChunks][];
            for (int c = 0; c < nChunks; c++) {
                long[] trozo = new long[porChunk[c]];
                if (trozo.length > 0) {
                    plano.position(inicioChunk[c]);
                    plano.get(trozo);
                }
                salida[c] = trozo;
            }

            LOTES.incrementAndGet();
            CHUNKS.addAndGet(nChunks);
            if (TRAMOS) {
                long ahora = System.nanoTime();
                NS_BAJADA.addAndGet(ahora - t_bajada);
                NS_DESPACHO.addAndGet(ahora - t_despacho);
            }
            return salida;
        } catch (Throwable t) {
            roto = true;
            CAIDAS.incrementAndGet();
            return null;
        }
    }

    /**
     * [DELTA] (2026-10-28) LOTE DE CELDA: N chunks (16 con LADO=4) en UN SOLO despacho.
     *
     * <p><b>QUE ARREGLA</b>: el lote de {@code grafoEnLote} junta lo que llegue en la ventana, y
     * medido el lote medio fue 1,10-1,16 porque el pipeline nunca tiene mas de un chunk dentro de
     * CARVERS. Esta entrada NO depende de la cadencia: el que llama ya tiene los N chunks en la
     * mano (la celda entera), asi que el lote es N por construccion. (^o^)</p>
     *
     * <p><b>ORDEN</b>: replica el concatenado de {@code bucleLote}, incluido el REMAPEO de los
     * indices de tunel de canon (la tabla de anchuras es comun, cada chunk aporta la suya). El
     * rango por chunk es contiguo, que es lo que indexa el kernel. (mu_mu)</p>
     *
     * <p>Devuelve {@code null} si el device no esta o el kernel falla: el llamador decide (aqui
     * se cae al oraculo de CPU, nunca a geometria a medias). (o_-)</p>
     */
    public static long[][] grafoDeLote(double[][] elipsoidesPorChunk, double[][] anchurasPorChunk,
                                       int[] coords, int minY, int genDepth) {
        int n = coords.length / 2;
        if (n == 0) {
            return new long[0][];
        }
        if (elipsoidesPorChunk.length < n || anchurasPorChunk.length < n) {
            return null;
        }
        int totalE = 0;
        int totalA = 0;
        for (int c = 0; c < n; c++) {
            totalE += elipsoidesPorChunk[c].length;
            totalA += anchurasPorChunk[c].length;
        }
        double[] elip = new double[totalE];
        double[] anch = new double[totalA];
        int[] rango = new int[n * 2];
        int posE = 0;
        int posA = 0;
        int celdas = 0;
        for (int c = 0; c < n; c++) {
            int largo = elipsoidesPorChunk[c].length;
            System.arraycopy(elipsoidesPorChunk[c], 0, elip, posE, largo);
            // [DELTA] el tunel de canon apunta a la tabla COMUN: se desplaza por el offset
            // acumulado, igual que en `bucleLote` (si difiere, la mascara cambia). (x_x)
            int baseTunel = posA / Math.max(1, genDepth);
            if (baseTunel > 0) {
                for (int k = 7; k < largo; k += CarveGraph.CAMPOS) {
                    if (elip[posE + k] >= 0) {
                        elip[posE + k] += baseTunel;
                    }
                }
            }
            posE += largo;
            System.arraycopy(anchurasPorChunk[c], 0, anch, posA, anchurasPorChunk[c].length);
            posA += anchurasPorChunk[c].length;
            rango[2 * c] = celdas;
            celdas += largo / CarveGraph.CAMPOS;
            rango[2 * c + 1] = celdas;
        }
        return grafos(elip, anch, rango, coords, minY, genDepth);
    }

    /** Despacha el kernel con `gws = n` y espera. (o_-) */
    /**
     * [DELTA] (2026-10-28) ARBITRAJE (A1 de docs/plans/arbitro-gpu.md): el lote de carvers ya NO
     * despacha por su cuenta. Pasa por `OrganelliumGpuDispatcher` con prioridad ESQUELETO, que es
     * MAS BAJA que el CUADRO del coral.
     *
     * A1-bis (MEDIDO): la primera version metia `clFinish` DENTRO del consumidor y fue PEOR
     * (`CARVERS` 16,641 ms y el coral caducando igual). Un arbitro de un solo hilo no puede
     * esperar a nadie: mientras hacia `clFinish` no podia atender al coral. Ahora:
     *   1) el consumidor solo ENCOLA (`clEnqueueNDRangeKernel`, microsegundos) y sale;
     *   2) el que espera hace su `clFinish` en SU hilo (la cola es del hilo del lote, landmine 19).
     * Encolar y esperar en hilos distintos es seguro porque la cola se usa EN SECUENCIA.
     */
    private static boolean despachar(Recursos r, int n) {
        Boolean encolado = OrganelliumGpuDispatcher.ejecutar(
                OrganelliumGpuDispatcher.PRIO_ESQUELETO, () -> encolar(r, n));
        if (encolado == null) {
            // Timeout del arbitro: la peticion pudo quedar en vuelo => se abandona el camino GPU.
            roto = true;
            CAIDAS.incrementAndGet();
            return false;
        }
        if (!encolado) {
            return false;
        }
        // La espera es de ESTE hilo, nunca del consumidor.
        if (clFinish(r.cola) != CL_SUCCESS) {
            roto = true;
            CAIDAS.incrementAndGet();
            return false;
        }
        return true;
    }

    /** Solo encola (lo llama el consumidor del arbitro). No espera. (o_O) */
    private static boolean encolar(Recursos r, int n) {
        PointerBuffer gws = memCallocPointer(1);
        gws.put(0, n);
        int e = clEnqueueNDRangeKernel(r.cola, r.kernel, 1, (PointerBuffer) null, gws,
                (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
        memFree(gws);
        if (e != CL_SUCCESS) {
            roto = true;
            CAIDAS.incrementAndGet();
            return false;
        }
        return true;
    }

    /** Salida vacia por chunk (nada que tallar). (mu_mu) */
    private static long[][] vacio(int nChunks) {
        long[][] v = new long[nChunks][];
        for (int i = 0; i < nChunks; i++) {
            v[i] = new long[0];
        }
        return v;
    }

    /** Host buffer de doubles reutilizado. (o_-) */
    /** Sube floats (camino fp32). (o_-) */
    private static ByteBuffer subirF(ByteBuffer buf, float[] datos, long bytes) {
        if (buf == null || buf.capacity() < bytes) {
            buf = BufferUtils.createByteBuffer((int) bytes);
        }
        buf.clear();
        buf.asFloatBuffer().put(datos);
        return buf;
    }

    /** double[] -> float[] (la conversion se paga una vez por lote, no por bloque). (mu_mu) */
    private static float[] aFloat(double[] v) {
        float[] f = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            f[i] = (float) v[i];
        }
        return f;
    }

    private static ByteBuffer subir(ByteBuffer buf, double[] datos, long bytes) {
        if (buf == null || buf.capacity() < bytes) {
            buf = BufferUtils.createByteBuffer((int) bytes);
        }
        buf.clear();
        buf.asDoubleBuffer().put(datos);
        return buf;
    }

    private static ByteBuffer subirInt(ByteBuffer buf, int[] datos, long bytes) {
        if (buf == null || buf.capacity() < bytes) {
            buf = BufferUtils.createByteBuffer((int) bytes);
        }
        buf.clear();
        buf.asIntBuffer().put(datos);
        return buf;
    }

    private static synchronized long programa(OrganelliumGpuDevice dev, boolean fp32) {
        long cache = fp32 ? programaF32 : programaF64;
        if (cache != 0) {
            return cache;
        }
        if (roto) {
            return 0;
        }
        try (var in = CarveGpu.class.getResourceAsStream(KERNEL)) {
            if (in == null) {
                roto = true;
                return 0;
            }
            String src = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long p = clCreateProgramWithSource(dev.context(), new CharSequence[]{src}, err);
            if (p == 0 || err.get(0) != CL_SUCCESS) {
                roto = true;
                return 0;
            }
            PointerBuffer devs = memCallocPointer(1);
            devs.put(0, dev.device());
            // fp32 = default del host; sin opcion, el #ifndef del .cl deja double. (o_O)
            int build = clBuildProgram(p, devs, fp32 ? "-DREAL=float" : "", null, 0);
            memFree(devs);
            if (build != CL_SUCCESS) {
                System.err.println("[carversGpu] clBuildProgram fallo err=" + build
                        + " log=" + logBuild(p, dev.device()));
                roto = true;
                return 0;
            }
            if (fp32) {
                programaF32 = p;
            } else {
                programaF64 = p;
            }
            return p;
        } catch (Throwable t) {
            roto = true;
            return 0;
        }
    }

    private static String logBuild(long prog, long device) {
        try {
            PointerBuffer tam = BufferUtils.createPointerBuffer(1);
            if (clGetProgramBuildInfo(prog, device, CL_PROGRAM_BUILD_LOG, (ByteBuffer) null, tam)
                    != CL_SUCCESS) {
                return "(sin log)";
            }
            int bytes = (int) tam.get(0);
            ByteBuffer buf = BufferUtils.createByteBuffer(Math.max(bytes, 1));
            if (clGetProgramBuildInfo(prog, device, CL_PROGRAM_BUILD_LOG, buf, null) != CL_SUCCESS) {
                return "(sin log)";
            }
            byte[] b = new byte[buf.remaining()];
            buf.get(b);
            return new String(b, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return "(log ilegible: " + t + ")";
        }
    }


    // ================================================================== LOTE
    //
    // Medido 28/10 (maquina limpia, pareado r10): despachar POR CHUNK cuesta ~3,2 ms, que es
    // exactamente lo que cuesta el carver en CPU => -19,4 % y cero ganancia. Este despachador
    // agrupa hasta LOTE_MAX chunks por despacho en UN hilo propio (una cola, un kernel: landmine
    // 19 se cumple porque solo ese hilo toca su cola).
    //
    // Los hilos de worldgen que llaman a `grafoEnLote` BLOQUEAN hasta tener su array: es lo que
    // exige `applyCarvers` (necesita las posiciones para aplicarlas en orden). El hilo del lote es
    // independiente del pool de worldgen, asi que no puede haber deadlock por saturacion.
    public static final int LOTE_MAX = 16;

    /**
     * [DELTA] (2026-10-28) VENTANA DE COALESCENCIA en microsegundos. Con 0 se comporta como
     * antes (drainTo sin esperar) y el lote medio es 1,02 (medido). Con ventana, el hilo del
     * lote espera hasta N us a que otras solicitudes entren en la cola antes de despachar: es
     * la unica forma de tener >=8 unidades por despacho cuando los drains estan desincronizados
     * (ley L14). Coste: hasta N us de latencia por despacho; ahorro: un despacho de ~3,2 ms
     * repartido entre los chunks del lote. (o_O)
     *
     * <p><b>MEDIDO 28/10: la ventana NO sirve con drains desincronizados.</b> Con 10 drains y
     * 400 us el lote medio paso de 1,10 a 1,16 (y la tasa -7,5 %): la cola esta vacia porque un
     * hilo pasa solo el ~12 % de su tiempo dentro de CARVERS, asi que el numero esperado de
     * solicitudes simultaneas es ~1. Concurrencia ENTRE centros != concurrencia DENTRO de la
     * fase. La palanca real es la CAPA (25 posiciones independientes por centro, radio de
     * escritura 0): paralelizarla da >=8 unidades con UN solo centro. Default 0 = sin coste.</p>
     */
    public static final long VENTANA_NS = Math.max(0L,
            Long.getLong("organellium.gpu.carvers.ventana.us", 0L)) * 1_000L;

    private static final java.util.concurrent.LinkedBlockingQueue<Solicitud> COLA_LOTE =
            new java.util.concurrent.LinkedBlockingQueue<>();
    private static volatile boolean loteArrancado;
    private static final AtomicLong LOTE_DESPACHOS = new AtomicLong();

    /** Peticion de un chunk: quien la envia espera su array. (o_-) */
    private static final class Solicitud {
        final double[] elipsoides;
        final double[] anchuras;
        final int chunkX;
        final int chunkZ;
        final int minY;
        final int genDepth;
        final java.util.concurrent.CountDownLatch listo = new java.util.concurrent.CountDownLatch(1);
        volatile long[] resultado;

        Solicitud(double[] elipsoides, double[] anchuras, int chunkX, int chunkZ, int minY,
                  int genDepth) {
            this.elipsoides = elipsoides;
            this.anchuras = anchuras;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.minY = minY;
            this.genDepth = genDepth;
        }
    }

    /**
     * Encola el chunk y BLOQUEA hasta que el hilo del lote devuelve su geometria. null = sin GPU o
     * fallo (el llamador usa CPU). (o_O)
     */
    public static long[] grafoEnLote(double[] elipsoides, double[] anchuras, int chunkX, int chunkZ,
                                     int minY, int genDepth) {
        if (!disponible()) {
            return null;
        }
        arrancarLote();
        Solicitud sol = new Solicitud(elipsoides, anchuras, chunkX, chunkZ, minY, genDepth);
        COLA_LOTE.add(sol);
        try {
            sol.listo.await();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return null;
        }
        return sol.resultado;
    }

    private static synchronized void arrancarLote() {
        if (loteArrancado) {
            return;
        }
        loteArrancado = true;
        Thread t = new Thread(CarveGpu::bucleLote, "organellium-carve-gpu");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Rellena el lote hasta LOTE_MAX o hasta que venza la ventana. Sin ventana se comporta como
     * el `drainTo` de antes (una pasada, sin esperar). (mu_mu)
     */
    private static void coalescer(java.util.List<Solicitud> lote) {
        if (VENTANA_NS <= 0L) {
            COLA_LOTE.drainTo(lote, LOTE_MAX - 1);
            return;
        }
        long limite = System.nanoTime() + VENTANA_NS;
        while (lote.size() < LOTE_MAX) {
            long resto = limite - System.nanoTime();
            if (resto <= 0L) {
                break;
            }
            Solicitud s;
            try {
                s = COLA_LOTE.poll(resto, java.util.concurrent.TimeUnit.NANOSECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            if (s == null) {
                break;
            }
            lote.add(s);
        }
    }

    /** Toma lo que haya (al menos 1, hasta LOTE_MAX) y lo despacha de UNA vez. (o_-) */
    private static void bucleLote() {
        java.util.List<Solicitud> lote = new java.util.ArrayList<>(LOTE_MAX);
        while (true) {
            try {
                lote.clear();
                Solicitud primera = COLA_LOTE.take();
                lote.add(primera);
                coalescer(lote); // [DELTA] ventana: deja entrar a los demas antes de despachar (o_-)

                int n = lote.size();
                double[] elip;
                double[] anch;
                int[] rango = new int[n * 2];
                int[] coords = new int[n * 2];
                int totalDobles = 0;
                for (Solicitud sol : lote) {
                    totalDobles += sol.elipsoides.length;
                }
                elip = new double[totalDobles];
                int totalAnch = 0;
                for (Solicitud sol : lote) {
                    totalAnch += sol.anchuras.length;
                }
                anch = new double[totalAnch];
                int posE = 0;
                int posA = 0;
                int celdas = 0;
                for (int i = 0; i < n; i++) {
                    Solicitud sol = lote.get(i);
                    System.arraycopy(sol.elipsoides, 0, elip, posE, sol.elipsoides.length);
                    posE += sol.elipsoides.length;
                    // Las anchuras se concatenan y los indices de tunel se remapean por chunk.
                    int baseTunel = posA / Math.max(1, sol.genDepth);
                    if (baseTunel > 0) {
                        for (int k = 7; k < sol.elipsoides.length; k += CarveGraph.CAMPOS) {
                            if (elip[posE - sol.elipsoides.length + k] >= 0) {
                                elip[posE - sol.elipsoides.length + k] += baseTunel;
                            }
                        }
                    }
                    System.arraycopy(sol.anchuras, 0, anch, posA, sol.anchuras.length);
                    posA += sol.anchuras.length;
                    rango[2 * i] = celdas;
                    celdas += sol.elipsoides.length / CarveGraph.CAMPOS;
                    rango[2 * i + 1] = celdas;
                    coords[2 * i] = sol.chunkX;
                    coords[2 * i + 1] = sol.chunkZ;
                }

                long[][] salida = grafos(elip, anch, rango, coords, lote.get(0).minY,
                        lote.get(0).genDepth);
                LOTE_DESPACHOS.incrementAndGet();
                for (int i = 0; i < n; i++) {
                    Solicitud sol = lote.get(i);
                    sol.resultado = (salida == null || i >= salida.length) ? null : salida[i];
                    sol.listo.countDown();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                CAIDAS.incrementAndGet();
                for (Solicitud sol : lote) {
                    sol.resultado = null;
                    sol.listo.countDown();
                }
            }
        }
    }

    /** Despachos reales del hilo de lote (para saber el tamano medio de lote). (mu_mu) */
    public static long despachosLote() {
        return LOTE_DESPACHOS.get();
    }

    public static String resumen() {
        long lotes = LOTES.get();
        long chunks = CHUNKS.get();
        long medio = lotes == 0 ? 0 : (chunks * 100 / lotes);
        String base = "carversGpu(" + (fp32() ? "f32" : "f64") + ") lotes=" + lotes + " chunks=" + chunks + " caidas="
                + CAIDAS.get() + " desbordes=" + DESBORDES.get()
                + " loteMedio=" + (medio / 100) + "." + (medio % 100) + " ventanaUs=" + (VENTANA_NS / 1_000L);
        if (!TRAMOS || chunks == 0) {
            return base;
        }
        // [DELTA] tramos por chunk en microsegundos: separa coste de CPU de coste de round-trip. (x_x)
        long bus = NS_BUSCAR.get() / chunks / 1_000L;
        long cam = NS_CAMINAR.get() / chunks / 1_000L;
        long des = NS_DESPACHO.get() / chunks / 1_000L;
        long apl = NS_APLICAR.get() / chunks / 1_000L;
        long sub = NS_SUBIDA.get() / chunks / 1_000L;
        long ker = NS_KERNEL.get() / chunks / 1_000L;
        long baj = NS_BAJADA.get() / chunks / 1_000L;
        return base + " us/chunk buscar=" + bus + " caminar=" + cam + " despacho=" + des
                + " [subida=" + sub + " kernel=" + ker + " bajada=" + baj + "]"
                + " aplicar=" + apl + " suma=" + (bus + cam + des + apl);
    }
}