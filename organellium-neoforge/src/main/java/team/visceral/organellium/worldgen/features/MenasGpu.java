// [DELTA] (2026-11-12) - Module: neoforge
//
// FASE 2 DE LAS MENAS: DRIVER DEL KERNEL DEL WALK (ADR-0023, docs/plans/menas-gpu.md).
//
// QUE PROBLEMA RESUELVE: `OreFeature.doPlace` son **4,69 ms/chunk** de los 11,32 de FEATURES, y el
// 78 % de eso es GEOMETRIA pura (RNG + lerps + elipsoides + poda), no lectura del mundo. Medido con
// `-Dorganellium.polisoma.sonda=true`: `doPlaceMs=1355 predicadoMs=301 restoMs=1054`. Este kernel se
// lleva esa geometria; el predicado (`canPlaceOre`, que necesita leer bloques) se queda en la CPU.
//
// LA FRONTERA CPU/GPU, y por que esta donde esta:
//   - La CABECERA de `place` (nextFloat, 2 x nextInt(3), los sin/cos, las cotas y el bucle de
//     `getHeight`) se queda en la CPU: `Mth.sin` es una TABLA de 65536 floats que se replica exacta,
//     pero `Math.sin`/`Math.cos` los usa la cabecera y ninguna GPU garantiza los mismos bits. Sacarlos
//     del kernel elimina la unica fuente de divergencia que no se puede cerrar. El coste es 4 sorteos
//     y 2 trigonometricas por vena: ruido.
//   - El WALK (`size` nextDouble + poda + recorrido) va al device. Su unico PRNG es
//     `nextDouble`, que es aritmetica ENTERA mas un producto por 2^-53 (exacto), asi que es
//     bit-a-bit reproducible.
//
// CONTRATO CON EL LLAMADOR: devuelve `null` si no hay device o la compilacion falla, y `null` en la
// entrada de la vena que el kernel declino (size>64, caja que no cabe, desborde del carril). El
// llamador RECALCULA esas con `MenaGenerador`: el respaldo no es un extra, es el contrato.
//
// LA PUERTA es `difs=0` contra `MenaGenerador` (el oraculo), celda a celda y EN ORDEN.
// `MenasGpuParityTest`.
package team.visceral.organellium.worldgen.features;

import static org.lwjgl.opencl.CL10.CL_MEM_READ_ONLY;
import static org.lwjgl.opencl.CL10.CL_MEM_READ_WRITE;
import static org.lwjgl.opencl.CL10.CL_MEM_WRITE_ONLY;
import static org.lwjgl.opencl.CL10.CL_PROGRAM_BUILD_LOG;
import static org.lwjgl.opencl.CL10.CL_SUCCESS;
import static org.lwjgl.opencl.CL10.clBuildProgram;
import static org.lwjgl.opencl.CL10.clCreateBuffer;
import static org.lwjgl.opencl.CL10.clCreateKernel;
import static org.lwjgl.opencl.CL10.clCreateProgramWithSource;
import static org.lwjgl.opencl.CL10.clEnqueueNDRangeKernel;
import static org.lwjgl.opencl.CL10.clEnqueueReadBuffer;
import static org.lwjgl.opencl.CL10.clEnqueueWriteBuffer;
import static org.lwjgl.opencl.CL10.clGetProgramBuildInfo;
import static org.lwjgl.opencl.CL10.clReleaseKernel;
import static org.lwjgl.opencl.CL10.clReleaseMemObject;
import static org.lwjgl.opencl.CL10.clReleaseProgram;
import static org.lwjgl.opencl.CL10.clSetKernelArg1i;
import static org.lwjgl.opencl.CL10.clSetKernelArg1p;
import static org.lwjgl.system.MemoryUtil.memCallocPointer;
import static org.lwjgl.system.MemoryUtil.memFree;

import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

public final class MenasGpu {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Menas");

    private static final String RECURSO = "/assets/organellium/gpu/menas.cl";

    /** ints por vena en `paramsI`: xMin,yMin,zMin,xSpan,ySpan,size,base,cap. (o_-) */
    public static final int PASO_I = 8;
    /** doubles por vena en `paramsD`: d0..d5. (o_-) */
    public static final int PASO_D = 6;
    /** longs por vena en `paramsL`: seedLo, seedHi. (o_-) */
    public static final int PASO_L = 2;
    /** ints por celda en la salida: x, y, z, vena. (o_-) */
    public static final int PASO_CELDA = 4;

    /**
     * Celdas por vena en el buffer de salida. Es un TECHO DE MEMORIA, no de calidad: la vena que lo
     * pase se declina (`cuentas[v] = -1`) y la CPU la recalcula. Medido en el censo: 79 celdas de
     * media por vena y ~650 en las grandes de `size=64`. (x_x)
     */
    /** [DELTA] Leer las metas cuesta un round-trip: solo cuando se esta midiendo. (o_-) */
    private static final boolean LEER_METAS = Boolean.getBoolean("organellium.menas.metas");
    public static final int CAP_POR_VENA =
            Math.max(256, Integer.getInteger("organellium.menas.capPorVena", 1024));

    /**
     * [DELTA] (2026-11-12) Celdas que se le reservan a UNA vena segun su talla. Antes eran 1024
     * fijas para todas: con un lote de 16 venas eso son 131 KB de lectura por despacho para usar
     * ~20. La formula sale de lo medido (size 4 -> 2, 9 -> 8, 33 -> 120, 64 -> 702) con aire:
     * si una vena lo pasa, se declina y la CPU la recalcula, asi que quedarse corto solo cuesta
     * velocidad, nunca correccion. (o_-)
     */
    public static int capPara(int size) {
        return Math.max(16, Math.min(CAP_POR_VENA, 8 + size * size / 3));
    }

    /** Techo de venas por sub-lote (el buffer de salida lo acota la suma de capacidades). (o_-) */
    private static final int MAX_LOTE =
            Math.max(64, Integer.getInteger("organellium.menas.lote", 512));

    /** La tabla de `Mth.sin`: 65536 floats, se reconstruye EXACTA con la misma formula. (o_-) */
    private static final int SIN_N = 65536;
    private static final float[] SIN = new float[SIN_N];

    static {
        for (int i = 0; i < SIN_N; i++) {
            SIN[i] = (float) Math.sin((double) i * Math.PI * 2.0 / 65536.0);
        }
    }

    private static volatile long programa;
    private static volatile boolean compilacionFallida;
    private static volatile String motivoFallo;

    private static final AtomicLong despachos = new AtomicLong();
    private static final AtomicLong declinadas = new AtomicLong();
    private static final AtomicLong celdas = new AtomicLong();
    private static final AtomicLong esperaNs = new AtomicLong();
    /** [DELTA] Bytes que se traen del device: el numero que dice si la lectura pesa. (o_-) */
    private static final AtomicLong leerBytes = new AtomicLong();

    public static long leerBytes() {
        return leerBytes.get();
    }

    /** [DELTA] Diagnostico del ultimo despacho: lo que conto el DEVICE, no lo que conto el host. (x_x) */
    private static volatile int ultimoCeldas = -1;
    private static volatile int ultimoDeclinadas = -1;
    private static volatile int ultimoCanario = -1;
    private static volatile int[] ultimasMetas = new int[8];

    /** [DELTA] metas[4..7]: volcado de geometria de la vena 192 (diagnostico). (x_x) */
    public static int[] ultimasMetas() {
        return ultimasMetas;
    }

    public static int ultimoCeldas() {
        return ultimoCeldas;
    }

    public static int ultimoDeclinadas() {
        return ultimoDeclinadas;
    }

    public static int ultimoCanario() {
        return ultimoCanario;
    }

    private MenasGpu() {
    }

    /** Una vena: todo lo que la CPU sabe de ella antes del walk. (mu_mu) */
    public record Peticion(long seedLo, long seedHi, int size,
                           double d0, double d1, double d2, double d3, double d4, double d5,
                           int xMin, int yMin, int zMin, int xSpan, int ySpan) {
    }

    public static boolean disponible() {
        return !compilacionFallida;
    }

    public static String motivoFallo() {
        return motivoFallo;
    }

    public static long despachos() {
        return despachos.get();
    }

    public static long declinadas() {
        return declinadas.get();
    }

    public static long celdas() {
        return celdas.get();
    }

    public static long esperaMs() {
        return esperaNs.get() / 1_000_000L;
    }

    /**
     * [DELTA] (2026-11-12) La CABECERA de `OreFeature.place`, corrida sobre un clon del PRNG: deja
     * los centros (d0..d5), las cotas y la SEMILLA YA AVANZADA, que es lo que necesita el kernel.
     *
     * <p>Se hace aqui y no en el device a proposito: `Mth.sin` es una tabla y se puede replicar,
     * pero `Math.sin`/`Math.cos` de la cabecera no tienen garantia de bits en GPU. Asi el unico
     * calculo trigonometrico vive en la CPU y la igualdad con el oraculo es por construccion. (^o^)</p>
     */
    /**
     * [DELTA] (2026-11-12) La CABECERA de `OreFeature.place`, pero consumiendo el `RandomSource`
     * REAL. Dos cosas a la vez:
     *
     * <p><b>Los sorteos</b>: 1 `nextFloat` + 2 `nextInt(3)`, que es exactamente lo que gasta
     * vanilla (lineas 28/36/37 del extract) antes de decidir nada.</p>
     *
     * <p><b>POR QUE TIENE QUE SER EL REAL Y NO UN CLON</b>: el `RandomSource` de una colocacion es
     * COMPARTIDO con los modificadores de placement, y `InSquarePlacement` sortea
     * `nextInt(16)` x2 POR CADA posicion, de forma perezosa dentro del mismo `stream.forEach`. Si
     * cancelamos `place` sin gastar lo que vanilla gastaria, la colocacion siguiente de la MISMA
     * feature sortea otra posicion y el yacimiento entero cambia de sitio. Fue el primer fallo del
     * enganche y no se ve en ningun contador: se ve en que el mundo sale distinto. (x_x)</p>
     *
     * <p>El `Peticion` que sale lleva el estado POSTERIOR a la cabecera, que es lo que el kernel
     * necesita para tirar el resto del walk el solo.</p>
     */
    public static Peticion cabecera(OreConfiguration cfg, RandomSource rng, BlockPos origen) {
        int size = cfg.size;
        float f = rng.nextFloat() * (float) Math.PI;
        float f1 = (float) size / 8.0F;
        int i = Mth.ceil(((float) size / 16.0F * 2.0F + 1.0F) / 2.0F);
        double d0 = (double) origen.getX() + Math.sin((double) f) * (double) f1;
        double d1 = (double) origen.getX() - Math.sin((double) f) * (double) f1;
        double d2 = (double) origen.getZ() + Math.cos((double) f) * (double) f1;
        double d3 = (double) origen.getZ() - Math.cos((double) f) * (double) f1;
        double d4 = (double) (origen.getY() + rng.nextInt(3) - 2);
        double d5 = (double) (origen.getY() + rng.nextInt(3) - 2);
        int k = origen.getX() - Mth.ceil(f1) - i;
        int l = origen.getY() - 2 - i;
        int i1 = origen.getZ() - Mth.ceil(f1) - i;
        int j1 = 2 * (Mth.ceil(f1) + i);
        int k1 = 2 * (2 + i);
        long[] post = MenasSombra.semillaActual(rng);
        return new Peticion(post[0], post[1], size, d0, d1, d2, d3, d4, d5, k, l, i1, j1, k1);
    }

    /**
     * [DELTA] (2026-11-12) El walk de vanilla consume `size` `nextDouble()` (uno por sub-bloque,
     * ANTES de la poda). Cancelar `place` sin gastarlos descuadra el stream igual que la cabecera,
     * asi que se gastan aqui: son dibujos de PRNG, no geometria. (o_-)
     */
    public static void walk(RandomSource rng, int size) {
        for (int q = 0; q < size; q++) {
            rng.nextDouble();
        }
    }

    /**
     * [DELTA] (2026-11-12) La vena a partir de una semilla CRUDA (sin `RandomSource` del mundo): la
     * usa la puerta del kernel, que trabaja con semillas sueltas. En el juego se usa `cabecera`,
     * que ademas gasta el stream de verdad. (o_-)
     */
    public static Peticion peticionDe(OreConfiguration cfg, long seedLo, long seedHi,
                                      BlockPos origen) {
        if (cfg == null || cfg.discardChanceOnAirExposure > 0.0F) {
            return null;
        }
        RandomSource rng = new WorldgenRandom(new XoroshiroRandomSource(seedLo, seedHi));
        return cabecera(cfg, rng, origen);
    }

    /**
     * El walk de un lote de venas en el device. Devuelve una lista del mismo tamano: por vena, sus
     * celdas como `[x,y,z, x,y,z, ...]`, o `null` si el kernel la declino (hay que hacerla en CPU).
     * Devuelve `null` (lista entera) si no hay device o el programa no compila. (o_-)
     */
    public static List<int[]> producirDirecto(List<Peticion> peticiones, int mundoMinY,
                                              int mundoMaxY) {
        if (peticiones == null || peticiones.isEmpty()) {
            return List.of();
        }
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (dev == null || !dev.isAvailable()) {
            return null;
        }
        long prog = programa(dev);
        if (prog == 0) {
            return null;
        }
        if (peticiones.size() <= MAX_LOTE) {
            return producirTramo(dev, prog, peticiones, mundoMinY, mundoMaxY);
        }
        List<int[]> todo = new ArrayList<>(peticiones.size());
        for (int i = 0; i < peticiones.size(); i += MAX_LOTE) {
            List<Peticion> trozo = peticiones.subList(i,
                    Math.min(peticiones.size(), i + MAX_LOTE));
            List<int[]> parte = producirTramo(dev, prog, trozo, mundoMinY, mundoMaxY);
            if (parte == null) {
                return null;
            }
            todo.addAll(parte);
        }
        return todo;
    }

    // ------------------------------------------------------------------ taller por hilo

    /**
     * Espacio de trabajo POR HILO: buffers, kernel y buffers de host. Cada worker de worldgen escribe
     * y lee los suyos, asi que no hay nada que compartir (mismo criterio que `ArbolesGpu`). (o_-)
     */
    private static final class Taller {
        long paraDevice = -1;
        long kernel;
        long bufI;
        long bufD;
        long bufL;
        long bufCuentas;
        long bufSalida;
        long bufMetas;
        long bufSin;
        int capN;
        int capSalidaInts;
        ByteBuffer hostI;
        ByteBuffer hostD;
        ByteBuffer hostL;
        ByteBuffer hostCuentas;
        ByteBuffer hostSalida;
        ByteBuffer hostMetas;
        PointerBuffer gws;
        final IntBuffer err = BufferUtils.createIntBuffer(1);
    }

    private static final ThreadLocal<Taller> TALLER = ThreadLocal.withInitial(Taller::new);

    private static List<int[]> producirTramo(OrganelliumGpuDevice dev, long prog,
                                             List<Peticion> peticiones, int mundoMinY,
                                             int mundoMaxY) {
        int n = peticiones.size();

        // [DELTA] (2026-11-12) El PREFIJO: cada vena reserva `capPara(size)` celdas y su `base` es
        // la suma de las anteriores, en INTS y ya por 4 (x, y, z, vena). Asi la lectura de vuelta
        // es exactamente lo que se usa, no n * 1024. (^o^)
        int[] base = new int[n];
        int[] cap = new int[n];
        int totalInts = 0;
        for (int i = 0; i < n; i++) {
            cap[i] = capPara(peticiones.get(i).size());
            base[i] = totalInts;
            totalInts += cap[i] * PASO_CELDA;
        }

        // [DELTA] + n: las cuentas viajan DETRAS de las celdas en el mismo buffer. (o_-)
        Taller t = taller(dev, prog, n, totalInts + n);
        if (t == null) {
            return null;
        }
        long cola = dev.colaMenas();

        ByteBuffer hi = t.hostI;
        hi.clear();
        IntBuffer vi = hi.asIntBuffer();
        ByteBuffer hd = t.hostD;
        hd.clear();
        DoubleBuffer vd = hd.asDoubleBuffer();
        ByteBuffer hl = t.hostL;
        hl.clear();
        LongBuffer vl = hl.asLongBuffer();
        for (int i = 0; i < n; i++) {
            Peticion p = peticiones.get(i);
            vi.put(p.xMin());
            vi.put(p.yMin());
            vi.put(p.zMin());
            vi.put(p.xSpan());
            vi.put(p.ySpan());
            vi.put(p.size());
            vi.put(base[i]);
            vi.put(cap[i]);
            vd.put(p.d0());
            vd.put(p.d1());
            vd.put(p.d2());
            vd.put(p.d3());
            vd.put(p.d4());
            vd.put(p.d5());
            vl.put(p.seedLo());
            vl.put(p.seedHi());
        }
        hi.limit(n * PASO_I * 4);
        hi.position(0);
        hd.limit(n * PASO_D * 8);
        hd.position(0);
        hl.limit(n * PASO_L * 8);
        hl.position(0);

        ByteBuffer hm = t.hostMetas;
        hm.clear();
        hm.limit(32);
        IntBuffer mv = hm.asIntBuffer();
        for (int q = 0; q < 8; q++) {
            mv.put(q, 0);
        }

        long t0 = System.nanoTime();
        try {
            if (clEnqueueWriteBuffer(cola, t.bufI, false, 0L, hi,
                    (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                fallar("write paramsI", -1);
                return null;
            }
            if (clEnqueueWriteBuffer(cola, t.bufD, false, 0L, hd,
                    (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                fallar("write paramsD", -1);
                return null;
            }
            if (clEnqueueWriteBuffer(cola, t.bufL, false, 0L, hl,
                    (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                fallar("write paramsL", -1);
                return null;
            }
            if (clEnqueueWriteBuffer(cola, t.bufMetas, false, 0L, hm,
                    (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                fallar("write metas", -1);
                return null;
            }

            clSetKernelArg1p(t.kernel, 0, t.bufI);
            clSetKernelArg1p(t.kernel, 1, t.bufD);
            clSetKernelArg1p(t.kernel, 2, t.bufL);
            clSetKernelArg1p(t.kernel, 3, t.bufSalida);
            clSetKernelArg1i(t.kernel, 4, n);
            clSetKernelArg1i(t.kernel, 5, totalInts);
            clSetKernelArg1i(t.kernel, 6, mundoMinY);
            clSetKernelArg1i(t.kernel, 7, mundoMaxY);
            clSetKernelArg1p(t.kernel, 8, t.bufSin);
            clSetKernelArg1p(t.kernel, 9, t.bufMetas);

            t.gws.put(0, n);
            int e = clEnqueueNDRangeKernel(cola, t.kernel, 1, (PointerBuffer) null, t.gws,
                    (PointerBuffer) null, (PointerBuffer) null, (PointerBuffer) null);
            if (e != CL_SUCCESS) {
                fallar("NDRange", e);
                return null;
            }

            // [DELTA] (2026-11-13) UNA SOLA LECTURA. Antes eran TRES bloqueantes (`cuentas`,
            // `salida`, `metas`) y en WDDM cada una fuerza un flush + espera de ~100 us: eso era
            // el coste FIJO de 0,28 ms por despacho con el device ocioso, que multiplicado por
            // 15 despachos/chunk se come todo el ahorro. Las cuentas viajan DETRAS de las celdas
            // en el mismo buffer, asi que se traen en la misma llamada. (x_x)
            ByteBuffer hs = t.hostSalida;
            hs.clear();
            hs.limit((totalInts + n) * 4);
            if (clEnqueueReadBuffer(cola, t.bufSalida, true, 0L, hs,
                    (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                fallar("read salida", -1);
                return null;
            }
            IntBuffer vs = hs.asIntBuffer();

            // [DELTA] Las metas son DIAGNOSTICO: se leen solo si alguien las pidio. En el camino
            // caliente no valen un round-trip. (o_-)
            if (LEER_METAS) {
                ByteBuffer hmt = t.hostMetas;
                hmt.clear();
                hmt.limit(32);
                if (clEnqueueReadBuffer(cola, t.bufMetas, true, 0L, hmt,
                        (PointerBuffer) null, (PointerBuffer) null) == CL_SUCCESS) {
                    IntBuffer vm = hmt.asIntBuffer();
                    ultimoDeclinadas = vm.get(1);
                    ultimoCanario = vm.get(3);
                }
            }
            List<int[]> out = new ArrayList<>(n);
            int total = 0;
            for (int v = 0; v < n; v++) {
                int c = vs.get(totalInts + v);
                if (c < 0) {
                    declinadas.incrementAndGet();
                    out.add(null);
                    continue;
                }
                int[] celdasVena = new int[c * 3];
                int off = base[v];
                for (int j = 0; j < c; j++) {
                    celdasVena[j * 3] = vs.get(off + j * PASO_CELDA);
                    celdasVena[j * 3 + 1] = vs.get(off + j * PASO_CELDA + 1);
                    celdasVena[j * 3 + 2] = vs.get(off + j * PASO_CELDA + 2);
                }
                out.add(celdasVena);
                total += c;
            }
            celdas.addAndGet(total);
            ultimoCeldas = total;
            despachos.incrementAndGet();
            leerBytes.addAndGet(totalInts * 4L);
            return out;
        } finally {
            esperaNs.addAndGet(System.nanoTime() - t0);
        }
    }

    // ------------------------------------------------------------------ recursos

    private static Taller taller(OrganelliumGpuDevice dev, long prog, int n, int necesitoInts) {
        Taller t = TALLER.get();
        if (t.paraDevice != dev.device()) {
            liberar(t);
            t.paraDevice = dev.device();
        }
        if (t.kernel == 0) {
            t.err.clear();
            long k = clCreateKernel(prog, "menas", t.err);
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

        int necesitoN = n;
        if (necesitoN > t.capN) {
            int nueva = Math.max(necesitoN, t.capN * 2);
            liberarEscalares(t);
            t.err.clear();
            t.bufI = clCreateBuffer(ctx, (long) CL_MEM_READ_ONLY, (long) nueva * PASO_I * 4L, t.err);
            t.bufD = clCreateBuffer(ctx, (long) CL_MEM_READ_ONLY, (long) nueva * PASO_D * 8L, t.err);
            t.bufL = clCreateBuffer(ctx, (long) CL_MEM_READ_ONLY, (long) nueva * PASO_L * 8L, t.err);
            t.bufCuentas = clCreateBuffer(ctx, (long) CL_MEM_WRITE_ONLY, (long) nueva * 4L, t.err);
            if (t.bufI == 0 || t.bufD == 0 || t.bufL == 0 || t.bufCuentas == 0) {
                fallar("createBuffer params", t.err.get(0));
                liberarEscalares(t);
                return null;
            }
            t.capN = nueva;
            t.hostI = BufferUtils.createByteBuffer(nueva * PASO_I * 4);
            t.hostD = BufferUtils.createByteBuffer(nueva * PASO_D * 8);
            t.hostL = BufferUtils.createByteBuffer(nueva * PASO_L * 8);
            t.hostCuentas = BufferUtils.createByteBuffer(nueva * 4);
        }

        if (necesitoInts > t.capSalidaInts) {
            int nueva = Math.max(necesitoInts, t.capSalidaInts * 2);
            if (t.bufSalida != 0) {
                clReleaseMemObject(t.bufSalida);
                t.bufSalida = 0;
            }
            t.err.clear();
            t.bufSalida = clCreateBuffer(ctx, (long) CL_MEM_WRITE_ONLY, (long) nueva * 4L, t.err);
            if (t.bufSalida == 0 || t.err.get(0) != CL_SUCCESS) {
                fallar("createBuffer salida", t.err.get(0));
                t.bufSalida = 0;
                return null;
            }
            t.capSalidaInts = nueva;
            t.hostSalida = BufferUtils.createByteBuffer(nueva * 4);
        }

        if (t.bufMetas == 0) {
            t.err.clear();
            t.bufMetas = clCreateBuffer(ctx, (long) CL_MEM_READ_WRITE, 32L, t.err);
            if (t.bufMetas == 0) {
                fallar("createBuffer metas", t.err.get(0));
                return null;
            }
            t.hostMetas = BufferUtils.createByteBuffer(32);
        }

        if (t.bufSin == 0) {
            // [DELTA] (2026-11-12) `BufferUtils.createByteBuffer` y NO `ByteBuffer.allocateDirect`:
            // el primero viene en ORDEN NATIVO y el segundo en BIG_ENDIAN, asi que su
            // `asFloatBuffer()` escribe los floats al reves. El device los leia como denormales
            // (~1e-41), o sea CERO: la tabla de senos llegaba vacia y todos los radios salian mal
            // (medido: `sintab[16384]` = 0 en vez de 1.0, y las venas grandes no emitian ni una
            // celda). Es la trampa que el proyecto ya evita en el resto de subidas. (x_x)
            ByteBuffer hs = BufferUtils.createByteBuffer(SIN_N * 4);
            java.nio.FloatBuffer vf = hs.asFloatBuffer();
            vf.put(SIN);
            hs.limit(SIN_N * 4);
            hs.position(0);
            t.err.clear();
            t.bufSin = clCreateBuffer(ctx, (long) CL_MEM_READ_ONLY, (long) SIN_N * 4L, t.err);
            if (t.bufSin == 0) {
                fallar("createBuffer sin", t.err.get(0));
                return null;
            }
            long colaSin = dev.colaMenas();
            if (clEnqueueWriteBuffer(colaSin, t.bufSin, true, 0L, hs,
                    (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                fallar("write sin", -1);
                clReleaseMemObject(t.bufSin);
                t.bufSin = 0;
                return null;
            }
        }
        return t;
    }

    private static void liberarEscalares(Taller t) {
        if (t.bufI != 0) {
            clReleaseMemObject(t.bufI);
            t.bufI = 0;
        }
        if (t.bufD != 0) {
            clReleaseMemObject(t.bufD);
            t.bufD = 0;
        }
        if (t.bufL != 0) {
            clReleaseMemObject(t.bufL);
            t.bufL = 0;
        }
        if (t.bufCuentas != 0) {
            clReleaseMemObject(t.bufCuentas);
            t.bufCuentas = 0;
        }
        t.capN = 0;
    }

    private static void liberar(Taller t) {
        if (t.kernel != 0) {
            clReleaseKernel(t.kernel);
            t.kernel = 0;
        }
        liberarEscalares(t);
        if (t.bufSalida != 0) {
            clReleaseMemObject(t.bufSalida);
            t.bufSalida = 0;
        }
        if (t.bufMetas != 0) {
            clReleaseMemObject(t.bufMetas);
            t.bufMetas = 0;
        }
        if (t.bufSin != 0) {
            clReleaseMemObject(t.bufSin);
            t.bufSin = 0;
        }
        t.capSalidaInts = 0;
    }

    private static void fallar(String donde, int codigo) {
        LOGGER.warn("[menas] fallo en {} (CL={})", donde, codigo);
    }

    /** Compila el programa una vez. Devuelve 0 si no se puede. (x_x) */
    private static long programa(OrganelliumGpuDevice dev) {
        if (programa != 0) {
            return programa;
        }
        if (compilacionFallida) {
            return 0;
        }
        synchronized (MenasGpu.class) {
            if (programa != 0) {
                return programa;
            }
            if (compilacionFallida) {
                return 0;
            }
            try (var in = MenasGpu.class.getResourceAsStream(RECURSO)) {
                if (in == null) {
                    compilacionFallida = true;
                    motivoFallo = "recurso " + RECURSO + " ausente";
                    return 0;
                }
                String fuente = new String(in.readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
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
                    LOGGER.error("[menas] no compila: {}", motivoFallo);
                    clReleaseProgram(prog);
                    return 0;
                }
                programa = prog;
                LOGGER.info("[menas] kernel compilado OK en {}", dev.nombreDispositivo());
                return prog;
            } catch (Throwable th) {
                compilacionFallida = true;
                motivoFallo = th.toString();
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
            ByteBuffer buf = BufferUtils.createByteBuffer(
                    (int) Math.min(tam + 1L, 4L * 1024L * 1024L));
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
            return "(" + t + ")";
        }
    }
}
