// [DELTA] Organellium (2026-10-18) - FASE GPU-R, etapa 2: produccion REGIONAL por delante.
//
// POR QUE ESTE ARCHIVO EXISTE (leer antes de tocarlo)
// ==================================================
// El camino GPU de esquinas arranco 10x MAS LENTO que la CPU (medido: 60.6 -> 6.1 ch/s) y
// producia terreno corrupto. La corrupcion se arreglo en etapa 1 (tipo del kernel, ver
// docs/plans/worldgen-vulkan.md 8.5/8.6). Lo que queda es la FORMA del despacho:
//
//   OrganelliumGpuBatchDispatcher: UN hilo, 1 round-trip SINCRONO por (chunk, filler) = 11
//   por chunk, y `awaitResult` bloqueando hasta 60 s al hilo de worldgen. El worker pagaba
//   la espera EN LA RUTA CRITICA y encima el 90% caia a vanilla => doble trabajo.
//
// Este productor invierte la relacion:
//   - produce un LATTICE COMPLETO DE REGION (REGION_AXIS x REGION_AXIS chunks) por filler,
//     en UNA llamada de kernel (n ~= 17*17*ny valores), no una por chunk;
//   - corre en hilos PROPIOS, en background: el worker de worldgen NUNCA espera;
//   - el chunk que pide y no encuentra el lattice arranca la produccion y cae a vanilla
//     (costo = el de siempre); los chunk siguientes de esa region YA lo encuentran servido.
//
// Es el "cachear por region + producir por delante + upsamplear en CPU" del General: la
// CPU sigue INTERPOLANDO el trilerp (no se toca), la GPU solo provee las esquinas.
//
// VOLUMEN (por que esto no puede perder en I/O): 11 fillers x 1225 esquinas x 4 B (fp32)
// ~= 54 KB por chunk => a 100 ch/s ~5 MB/s. El bus no es el cuello; la ESPERA si lo era.
//
// GUARDA DE CORRECCION: el col-cache (`col_fill`) es POR CHUNK (recibe gridBaseX/Z, cellW,
// colY del chunk que pide). Una region NO puede usar ese camino, asi que este productor
// solo acepta arboles con `columnSlots == 0`. En fp32 sale gratis (colCacheOn = !FP32 && ...);
// en fp64 hay que pasar `-Dorganellium.gpu.colcache=false`.
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.world.level.levelgen.DensityFunction;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Productor asincrono de lattices de esquinas por region (ver cabecera del archivo).
 */
public final class OrganelliumGpuRegionProducer {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** Chunks por lado de una region. 4 => un chunk de 16 bloques => 64 bloques por region. */
    public static final int REGION_AXIS = 4;
    private static final int REGION_BLOCKS = REGION_AXIS * 16;

    /** Lattices vivos por filler (LRU). Medido: con 16 el radio 10 (36 regiones) tiraba 4x de
     *  produccion por thrash; 48 cubre el working set. Memoria: 48 x 113 KB x 11 fillers ~= 60 MB.
     *  Ajustable para el sondeo de techo (que necesita que NADA se evicta). */
    private static final int MAX_REGIONS_PER_FILLER =
            Integer.getInteger("organellium.gpu.region.cache", 8);

    /**
     * SONDEO DE TECHO (2026-10-18): al primer pedido de un filler, producir TODA la zona
     * (cuadrado de +-PREWARM_BLOCKS bloques alrededor de esa region) ANTES de que la ola la
     * pida. Es la unica forma de medir el techo real de esta linea: con hit rate ~100%, cuanto
     * baja el fill? Si aun asi no baja, el trabajo de esquinas NO es una fraccion relevante del
     * fill (el trilerp por bloque se lo come) y la linea se cierra. 0 = apagado.
     */
    private static final int PREWARM_BLOCKS =
            Integer.getInteger("organellium.gpu.region.prewarm", 0);
    private static final Set<String> PREWARMED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Producciones en vuelo: techo anti-inundacion (un pregen pide muchas regiones).
     *  Ajustable: el sondeo de techo necesita un valor que cubra su prewarm. */
    private static final int MAX_INFLIGHT =
            Integer.getInteger("organellium.gpu.region.inflight", 48);

    public static final AtomicLong regionsProduced = new AtomicLong();
    public static final AtomicLong regionsServed = new AtomicLong();
    public static final AtomicLong requestsDropped = new AtomicLong();

    /**
     * [DELTA] (2026-10-22) Cuadros EN FABRICACION (ruta critica). La onda de esqueletos NO avanza
     * mientras haya uno: un recurso (la GPU), dos clases de trabajo (prefetch y ruta critica), y
     * la politica es que la ruta critica siempre gane. (o_O)
     */
    public static final java.util.concurrent.atomic.AtomicInteger CUADROS_EN_VUELO =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] SONDA: por que `requestAll` NO encola. Ya-esta = producido; en-vuelo = clave pegada. */
    public static final AtomicLong PASADAS_YA_ESTA = new AtomicLong();
    public static final AtomicLong PASADAS_EN_VUELO = new AtomicLong();
    public static final AtomicLong elementsProduced = new AtomicLong();

    /**
     * CAUSA DE LOS MISS, por indice. Sin esto la proxima iteracion es a ciegas: el hit rate
     * medido (272 columnas de ~121.000) puede venir de "no hay lattice", de geometria que no
     * coincide, de desalineacion o de limites. {@link #MISS_REASONS} nombra los indices.
     */
    private static final AtomicLong[] MISS = {
            new AtomicLong(), // 0 sin mapa para ese filler
            new AtomicLong(), // 1 sin lattice para esa region
            new AtomicLong(), // 2 geometria (cellW/cellH/minYCell/largo) no coincide
            new AtomicLong(), // 3 desalineado a cellW
            new AtomicLong(), // 4 fuera de los limites del lattice
    };
    public static final String[] MISS_REASONS =
            {"sin-mapa", "sin-lattice", "geometria", "desalineado", "fuera-de-limites"};

    /**
     * [DELTA] (2026-10-28) ACIERTOS y FALLOS del cache de lattice, contados en el UNICO sitio
     * donde se consulta. La pregunta que responde: con `REGION_AXIS=4` una "region" es
     * EXACTAMENTE una celda, asi que si el acierto es ~0 el cache solo ocupa memoria. (x_x)
     */
    public static final java.util.concurrent.atomic.AtomicLong ACIERTOS =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong FALLOS =
            new java.util.concurrent.atomic.AtomicLong();

    private static Lattice latDe(Map<Long, Lattice> perTree, long clave) {
        Lattice l = perTree.get(clave);   // OJO: NO latDe -> recursion infinita (landmine 26)
        if (l == null) {
            FALLOS.incrementAndGet();
        } else {
            ACIERTOS.incrementAndGet();
        }
        return l;
    }

    private static void miss(int reason) {
        MISS[reason].incrementAndGet();
    }

    /**
     * [DELTA] (2026-10-22) EL DIAGNOSTICO DEL PRODUCTOR en una linea. Los contadores de motivo
     * existian desde el principio y NUNCA se leyeron: sin esto, "cuadroNulo=412" no distingue
     * "no se ha producido todavia" (latencia/orden: S3) de "vivo pero EVICTADO" (LRU pequena) de
     * "geometria distinta" (contrato roto). (o_O)
     */
    public static String diagnostico() {
        StringBuilder sb = new StringBuilder();
        sb.append("regiones=").append(regionsProduced.get())
                .append(" servidas=").append(regionsServed.get())
                .append(" drops=").append(requestsDropped.get());
        for (int i = 0; i < MISS.length; i++) {
            sb.append(' ').append(MISS_REASONS[i].replace('-', '_')).append('=').append(MISS[i].get());
        }
        int vivas = 0;
        for (Map<Long, Lattice> m : REGIONS.values()) {
            vivas += m.size();
        }
        long bytes = 0L;
        for (Map<Long, Lattice> m : REGIONS.values()) {
            for (Lattice l : m.values()) {
                bytes += (long) (l.values == null ? l.puntos() : l.values.length) * 4L;  // float (C1/C3)
            }
        }
        long ac = ACIERTOS.get();
        long fa = FALLOS.get();
        // [DELTA] (2026-10-28) EL NUMERO QUE DECIDE el tamano del cache: si `hits` ~ 0, las 48
        // entradas por filler son memoria muerta y el rediseno es "sin cache". (x_x)
        sb.append(" hits=").append(ac).append(" misses=").append(fa)
                .append(" acierto=").append(ac + fa == 0 ? "-" : (100L * ac / (ac + fa)) + "%")
                .append(" MB=").append(bytes / 1048576L);
        sb.append(" vivas=").append(vivas).append(" arbolesVivos=").append(REGIONS.size())
                .append(" onda=").append(ONDA.size())
                .append(" yaEsta=").append(PASADAS_YA_ESTA.get())
                .append(" enVueloSkip=").append(PASADAS_EN_VUELO.get());
        return sb.toString();
    }

    /**
     * Lattice de esquinas de UNA region para UN filler: array denso indexado, no hash map
     * (O(1) y ~113 KB por region-filler en vez de cientos).
     *
     * <p>Coords: x = x0 + i*cellW, z = z0 + k*cellW, y = y0 + j*cellH
     * con idx = i + nx*k + nx*nz*j.
     */
    private static final class Lattice {
        /**
         * [DELTA] (2026-10-28) FLOAT, no double: el kernel `upsample` recibe `float*` y
         * `empaquetarEsqueleto` casteaba a float DESPUES de copiar. Guardabamos el doble de
         * precision de la que se usa => 113 KB -> 57 KB por entrada (-50 % de los 24 MB medidos).
         * `float -> double` es implicito, asi que ningun consumidor cambia. (x_x)
         */
        final float[] values;

        /** [DELTA] (2026-10-28, C3) El MISMO lattice en VRAM (0 = solo host). Es lo que permite
         *  que la celda lo consuma sin que cruce al host. (x_x) */
        long bufDev;
        /** Byte offset dentro de {@link #bufDev} (0: buffer propio). */
        int offBytes;
        final int x0, z0, y0;
        final int cellW, cellH;
        final int nx, nz, ny;
        /** Geometria declarada por el NoiseChunk que pidio: sirve para validar antes de servir. */
        final int minYCell, countY;
        /** [DELTA] (2026-10-26) Marca de uso para el desalojo (el `volatile` es barato y no toma
         *  monitor: `serve` corre ~1.384 veces por chunk en la ruta critica). */
        volatile long ultimoUso = System.nanoTime();

        Lattice(double[] valores, int x0, int z0, int y0, int cellW, int cellH,
                int nx, int nz, int ny, int minYCell, int countY) {
            // [DELTA] (2026-10-28) la conversion double->float se hace AQUI, UNA vez por lattice,
            // en vez de en cada celda que lo sirve. (x_x)
            float[] f = new float[valores.length];
            for (int i = 0; i < valores.length; i++) {
                f[i] = (float) valores[i];
            }
            this.values = f;
            this.bufDev = 0L;
            this.x0 = x0;
            this.z0 = z0;
            this.y0 = y0;
            this.cellW = cellW;
            this.cellH = cellH;
            this.nx = nx;
            this.nz = nz;
            this.ny = ny;
            this.minYCell = minYCell;
            this.countY = countY;
        }

        /** [DELTA] (2026-10-28, C3) Lattice que SOLO vive en VRAM (sin copia en host). (x_x) */
        Lattice(long bufDev, int x0, int z0, int y0, int cellW, int cellH,
                int nx, int nz, int ny, int minYCell, int countY) {
            this.values = null;
            this.bufDev = bufDev;
            this.offBytes = 0;
            this.x0 = x0;
            this.z0 = z0;
            this.y0 = y0;
            this.cellW = cellW;
            this.cellH = cellH;
            this.nx = nx;
            this.nz = nz;
            this.ny = ny;
            this.minYCell = minYCell;
            this.countY = countY;
        }

        /** [DELTA] (2026-10-28, C3) Suelta el buffer de VRAM (al desalojar). (x_x) */
        void liberar() {
            if (this.bufDev != 0L) {
                org.lwjgl.opencl.CL10.clReleaseMemObject(this.bufDev);
                this.bufDev = 0L;
            }
        }

        /** Valores por punto del lattice (para contabilidad de memoria). (o_-) */
        int puntos() {
            return this.nx * this.nz * this.ny;
        }
    }

    /**
     * filler -> regiones cacheadas (LRU por acceso).
     *
     * <p><b>OJO, LA CLAVE ES EL `Compiled`, NO EL FILLER.</b> Medido 2026-10-18: el objeto
     * `filler` (el `wrapped()` del interpolador) se crea **POR CHUNK** (4817 triggers de
     * prewarm para 441 chunks = ~11 por chunk = los mismos 11 interpoladores), asi que una
     * cache por IDENTIDAD de filler jamas puede servir a otro chunk: `sin-lattice=106.205`,
     * hit rate 0,17%. El `Compiled` SI es estable: hay uno por firma estructural
     * (`COMPILED` en la cache) y todos los chunks del mismo arbol lo comparten. Dos fillers
     * distintos con la MISMA firma valen lo mismo => compartir es correcto.
     */
    // LOCK-FREE (2026-10-18): `serve()` corre ~1.384 veces por chunk EN LA RUTA CRITICA.
    // Antes: Collections.synchronizedMap(IdentityHashMap) externo + synchronizedMap(LinkedHashMap)
    // adentro => DOS monitores por llamada con 6 threads. Ahora ConcurrentHashMap: cero locks.
    // La semantica sigue siendo por IDENTIDAD: `Compiled` no anula equals/hashCode, asi que el
    // hash por defecto es el de identidad (Object) => correcto para esta cache.
    /** [DELTA] (2026-10-26) Trazas del camino en linea (diagnostico, primeras N veces). */
    private static final java.util.concurrent.atomic.AtomicInteger TRAZA =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger TRAZA_LINEA =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger TRAZA_OK =
            new java.util.concurrent.atomic.AtomicInteger();

    private static final Map<String, Map<Long, Lattice>> REGIONS =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Regiones en vuelo, para no encolar dos veces lo mismo. */
    private static final Map<String, Set<Long>> INFLIGHT =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** [DELTA] Los arboles cuyo programa ya se preparo (prepare bloquea: una vez por arbol). */
    private static final Set<String> PREPARADOS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final ExecutorService POOL = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "organellium-gpu-region");
        t.setDaemon(true);
        return t;
    });

    private static volatile boolean disabled;

    private OrganelliumGpuRegionProducer() {
    }

    /**
     * [DELTA] (2026-10-23) SONDEO BARATO: esta el lattice de esta region ya producido?
     *
     * <p>POR QUE: `medula()` NO es una consulta — copia 5 x 14.161 doubles a `packed` y, si falta,
     * PIDE. Llamarla desde `tiene()` (que el latido ejecuta por CADA pendiente y CADA ronda)
     * generaba una tormenta: medido `sin_lattice=1.135.729` y `drops=840.842` con `servidas=57`.
     * Esto son 5 `containsKey`. (o_O)
     */
    public static boolean tieneLattice(OrganelliumDfClCompiler.Compiled compiled,
                                       int startX, int startZ, int minYCell, int cellH, int cellW) {
        if (compiled == null) {
            return false;
        }
        Map<Long, Lattice> perTree = REGIONS.get(fuente(compiled));
        if (perTree == null) {
            return false;
        }
        Lattice lat = latDe(perTree, regionKey(originOf(startX), originOf(startZ)));
        if (lat == null) {
            return false;
        }
        if (lat.cellH == cellH && lat.cellW == cellW && lat.minYCell == minYCell
                && lat.x0 == originOf(startX) && lat.z0 == originOf(startZ)) {
            lat.ultimoUso = System.nanoTime();
            return true;
        }
        return false;
    }

    /**
     * [DELTA] (2026-10-26) SONDA de una CELDA COMPLETA (todas sus regiones): la usa
     * `esqueletoListo`. Con LADO=8 una celda son 2x2 regiones y preguntar por una sola mentia.
     */
    public static boolean tieneCelda(OrganelliumDfClCompiler.Compiled compiled,
                                     int nxT, int nyT, int nzT,
                                     int startX, int startZ, int minYCell, int cellH, int cellW) {
        if (compiled == null || cellW <= 0 || nxT <= 0 || nzT <= 0) {
            return false;
        }
        Map<Long, Lattice> perTree = REGIONS.get(fuente(compiled));
        if (perTree == null) {
            return false;
        }
        int spanX = (nxT - 1) * cellW;
        int spanZ = (nzT - 1) * cellW;
        int ox0 = originOf(startX);
        int oz0 = originOf(startZ);
        int ox1 = originOf(startX + Math.max(0, spanX - 1));
        int oz1 = originOf(startZ + Math.max(0, spanZ - 1));
        for (int ox = ox0; ox <= ox1; ox += REGION_BLOCKS) {
            for (int oz = oz0; oz <= oz1; oz += REGION_BLOCKS) {
                Lattice lat = latDe(perTree, regionKey(ox, oz));
                if (lat == null || lat.cellH != cellH || lat.cellW != cellW
                        || lat.minYCell != minYCell || lat.x0 != ox || lat.z0 != oz
                        || lat.ny != nyT) {
                    return false;
                }
            }
        }
        return true;
    }

    private static long regionKey(int originX, int originZ) {
        return ((long) (originX >> 4) << 32) | ((originZ >> 4) & 0xFFFFFFFFL);
    }

    /**
     * [DELTA] (2026-10-28, C3) LOS VALORES DEL LATTICE, EN HOST, BAJO DEMANDA.
     *
     * <p>Con C3 el cache no guarda `float[]`: guarda el `cl_mem`. Un consumidor de CPU (los tests de
     * paridad y el camino de respaldo) pide aqui y se paga UNA lectura bloqueante. En el camino
     * caliente no se llama nunca. (x_x)
     */
    static float[] valoresDe(Lattice lat) {
        if (lat.values != null) {
            return lat.values;
        }
        int total = lat.nx * lat.nz * lat.ny;
        java.nio.ByteBuffer bb = org.lwjgl.BufferUtils.createByteBuffer(total * 4);
        int e = org.lwjgl.opencl.CL10.clEnqueueReadBuffer(
                OrganelliumGpuDevice.get().colaHilo(), lat.bufDev, true, lat.offBytes, bb,
                null, null);
        if (e != org.lwjgl.opencl.CL10.CL_SUCCESS) {
            LOGGER.warn("[W-GPU region] valoresDe: lectura={} (region {},{} {})",
                    e, lat.x0, lat.z0, lat.nx);
            return new float[0];
        }
        float[] out = new float[total];
        bb.asFloatBuffer().get(out);
        return out;
    }

    /** Origen de la region (en bloques) que contiene este bloque, alineado a 64. */
    public static int originOf(int block) {
        return block - Math.floorMod(block, REGION_BLOCKS);
    }

    /**
     * Sirve el array de esquinas desde el lattice de la region, SIN tocar la GPU y sin
     * bloquear. Todo-o-nada: si falta una sola entrada no escribe nada.
     *
     * @return true si el array quedo completo.
     */
    public static boolean serve(OrganelliumDfClCompiler.Compiled compiled, double[] array,
                               int startX, int startZ, int minYCell, int cellH, int cellW) {
        if (compiled == null) {
            miss(0);
            return false;
        }
        Map<Long, Lattice> perTree = REGIONS.get(fuente(compiled));
        if (perTree == null) {
            miss(0);
            return false;
        }
        // LA CLAVE ES EL ORIGEN DE LA REGION, no la columna cruda: `x >> 4` solo coincide con
        // `origin >> 4` dentro de los primeros 16 bloques de la region (techo 6,25%, medido
        // 0,17%). Bug encontrado con el sondeo de prewarm 2026-10-18. Lock-free: sin monitor.
        Lattice lat = latDe(perTree, regionKey(originOf(startX), originOf(startZ)));
        if (lat == null) {
            miss(1);
            return false;
        }
        // Validacion EXPLICITA de la geometria (no depender de que cellW/cellH sean
        // constantes por settings: si no coincide, es miss, no un indice mal calculado).
        if (lat.cellH != cellH || lat.cellW != cellW || cellW <= 0
                || lat.minYCell != minYCell || array.length > lat.ny) {
            miss(2);
            return false;
        }
        int dx = startX - lat.x0;
        int dz = startZ - lat.z0;
        if (dx < 0 || dz < 0 || dx % lat.cellW != 0 || dz % lat.cellW != 0) {
            miss(3);
            return false;
        }
        int ix = dx / lat.cellW;
        int iz = dz / lat.cellW;
        if (ix >= lat.nx || iz >= lat.nz) {
            miss(4);
            return false;
        }
        int base = ix + lat.nx * iz;
        int strideY = lat.nx * lat.nz;
        for (int j = 0; j < array.length; j++) {
            array[j] = lat.values[base + strideY * j];
        }
        regionsServed.incrementAndGet();
        return true;
    }

    /**
     * [DELTA] (2026-10-21) EL LATTICE COMPLETO de la region (la medula del coral).
     *
     * <p>{@link #serve} copia la COLUMNA del chunk que pide (el camino viejo, el del cache de
     * esquinas). La medula necesita el lattice ENTERO de la region (17 x 49 x 17 por filler),
     * porque interpola cada bloque contra las 8 esquinas de su celda.
     *
     * <p>El indice del lattice es {@code i + nx*k + nx*nz*j} (i=X, k=Z, j=Y), el MISMO que usa
     * el modo "slots" del compilador => la copia es directa, sin reordenar nada.
     *
     * @param out     destino (latSize doubles)
     * @param latSize el numero de valores del lattice (nx*ny*nz)
     * @return true si la region estaba servida
     */
    public static boolean serveLattice(OrganelliumDfClCompiler.Compiled compiled, double[] out,
                                        int latSize,
                                        int startX, int startZ, int minYCell, int cellH, int cellW) {
        if (cellW <= 0) {
            miss(0);
            return false;
        }
        int perAxis = REGION_BLOCKS / cellW + 1;
        int total = perAxis * perAxis;
        if (latSize % total != 0) {
            miss(2);
            return false;
        }
        int nyT = latSize / total;
        return servir(compiled, out, perAxis, nyT, perAxis, startX, startZ, minYCell, cellH,
                cellW);
    }

    /**
     * [DELTA] (2026-10-26) SIRVE UNA CELDA COSIENDO SUS REGIONES.
     *
     * <p>Cada region aporta su slab de {@code REGION_BLOCKS/cellW + 1} puntos por eje (17 con
     * cellW=4, con la esquina del vecino incluida). Una celda mayor que una region (B2: 128
     * bloques) se compone colocando cada slab en su sitio; los puntos compartidos del borde
     * coinciden por construccion (misma densidad, misma coordenada).
     *
     * <p>Todo-o-nada: si falta una region no escribe NADA (la celda cae a vanilla entera, nunca
     * a medias).
     */
    public static boolean servir(OrganelliumDfClCompiler.Compiled compiled, double[] out,
                                 int nxT, int nyT, int nzT,
                                 int startX, int startZ, int minYCell, int cellH, int cellW) {
        if (compiled == null || out == null || cellW <= 0 || nxT <= 0 || nyT <= 0 || nzT <= 0) {
            miss(0);
            return false;
        }
        int total = nxT * nyT * nzT;
        if (out.length < total) {
            miss(2);
            return false;
        }
        Map<Long, Lattice> perTree = REGIONS.get(fuente(compiled));
        if (perTree == null) {
            miss(0);
            return false;
        }
        int perAxis = REGION_BLOCKS / cellW + 1;
        int y0 = minYCell * cellH;
        // OJO: el ULTIMO punto del lattice (la esquina de interpolacion) lo aporta la propia
        // region que contiene el ultimo BLOQUE de la celda, no una region extra => el rango se
        // calcula con span-1. Con spanX se pediria la region siguiente y la celda nunca serviria.
        int spanX = (nxT - 1) * cellW;
        int spanZ = (nzT - 1) * cellW;
        int ox0 = originOf(startX);
        int oz0 = originOf(startZ);
        int ox1 = originOf(startX + Math.max(0, spanX - 1));
        int oz1 = originOf(startZ + Math.max(0, spanZ - 1));
        // 1) VALIDAR todo antes de escribir una sola celda (todo-o-nada).
        for (int ox = ox0; ox <= ox1; ox += REGION_BLOCKS) {
            for (int oz = oz0; oz <= oz1; oz += REGION_BLOCKS) {
                Lattice lat = latDe(perTree, regionKey(ox, oz));
                if (lat == null) {
                    miss(1);
                    sonda("MISS sin-lattice(multi)", compiled, startX, startZ,
                            "region(" + ox + "," + oz + ") sparse=" + perTree.size());
                    return false;
                }
                if (lat.cellH != cellH || lat.cellW != cellW || lat.minYCell != minYCell
                        || lat.x0 != ox || lat.z0 != oz || lat.y0 != y0
                        || lat.nx != perAxis || lat.nz != perAxis || lat.ny != nyT) {
                    miss(2);
                    sonda("MISS geometria(multi)", compiled, startX, startZ, "lat(nx=" + lat.nx
                            + ",nz=" + lat.nz + ",ny=" + lat.ny + ",x0=" + lat.x0 + ",z0="
                            + lat.z0 + ") vs pedido(nx=" + perAxis + ",ny=" + nyT + ",x0=" + ox
                            + ",z0=" + oz + ")");
                    return false;
                }
            }
        }
        // 2) COSER: cada region escribe su slab (los bordes coinciden: misma densidad).
        // [DELTA] (2026-10-28, C3) con el lattice en VRAM, `values` es null y se materializa AQUI
        // (una lectura bloqueante) solo si alguien pide el camino de CPU.
        float[] vals;
        for (int ox = ox0; ox <= ox1; ox += REGION_BLOCKS) {
            for (int oz = oz0; oz <= oz1; oz += REGION_BLOCKS) {
                Lattice lat = latDe(perTree, regionKey(ox, oz));
                lat.ultimoUso = System.nanoTime();
                int iBase = (ox - startX) / cellW;
                int kBase = (oz - startZ) / cellW;
                for (int j = 0; j < nyT; j++) {
                    for (int kk = 0; kk < perAxis; kk++) {
                        int k = kBase + kk;
                        if (k < 0 || k >= nzT) {
                            continue;
                        }
                        int dstRow = (j * nzT + k) * nxT;
                        int srcRow = (j * lat.nz + kk) * lat.nx;
                        for (int ii = 0; ii < perAxis; ii++) {
                            int i = iBase + ii;
                            if (i < 0 || i >= nxT) {
                                continue;
                            }
                            out[dstRow + i] = lat.values == null
                                    ? valoresDe(lat)[srcRow + ii] : lat.values[srcRow + ii];
                        }
                    }
                }
            }
        }
        regionsServed.incrementAndGet();
        return true;
    }


    /** [DELTA] Sonda del bloqueo (throttled: 24 avisos y luego 1 de cada 200). */
    private static final java.util.concurrent.atomic.AtomicInteger AVISOS_SONDA =
            new java.util.concurrent.atomic.AtomicInteger();

    private static void sonda(String que, OrganelliumDfClCompiler.Compiled compiled,
                              int startX, int startZ, String extra) {
        int n = AVISOS_SONDA.incrementAndGet();
        if (n > 24 && n % 200 != 0) {
            return;
        }
        LOGGER.info("[W-GPU region] SONDA #{} {}: arbol={} region({},{}) {}", n, que,
                OrganelliumGpuDfKernels.keyOf(compiled), originOf(startX), originOf(startZ),
                extra);
    }

    /** Las 4 primeras claves del mapa (regionX,regionZ) para comparar con lo pedido. */
    private static String muestra(Map<Long, Lattice> perTree) {
        StringBuilder sb = new StringBuilder("[");
        int i = 0;
        for (Long k : perTree.keySet()) {
            if (i >= 4) {
                sb.append("...");
                break;
            }
            if (i > 0) {
                sb.append(" ");
            }
            long clave = k;
            sb.append((int) (clave >> 32)).append(",").append((int) clave);
            i++;
        }
        return sb.append("]").toString();
    }

    /**
     * Pide (fire-and-forget) la produccion del lattice de la region que contiene
     * {@code startX/startZ} para este filler, **y la de sus 8 vecinas** (lookahead).
     *
     * <p>POR QUE EL LOOKAHEAD (medido 2026-10-18): sin el, el productor arranca DESPUES del
     * primer miss de la region y la ola de worldgen consume los 16 chunks de la region en
     * ~0,26 s, mientras cada produccion tarda 1-6 ms pero llega tarde => hit rate 0,17%
     * (210 columnas servidas de ~121.000) y 1700 producciones para ~396 necesarias.
     * Produciendo las vecinas, cuando la ola llega YA estan.
     *
     * <p>NO bloquea jamas.
     */
    public static void request(OrganelliumDfClCompiler.Compiled compiled,
                               int startX, int startZ, int cellW, int cellH,
                               int minYCell, int countY) {
        if (disabled || compiled == null || cellW <= 0 || cellH <= 0 || countY <= 0) {
            return;
        }
        // GUARDA: el col-cache es por chunk; una region no puede usarlo (ver cabecera).
        if (compiled.columnSlots != 0) {
            return;
        }
        int cx = originOf(startX);
        int cz = originOf(startZ);
        // LOOKAHEAD: medido 2026-10-18 (radius 10) => el lookahead de las 8 vecinas EMPEORA:
        // 1.8x mas lento que la CPU (67.8 -> 37.9 ch/s), fill 91.6 -> 192.8 ms/chunk, ~9100
        // producciones para ~700 pares (arbol,region) necesarios = 240x de trabajo tirado.
        // Motivo: 9 pedidos por miss + working set (36 regiones + anillo) que no entra en el
        // LRU => eviction -> reproceso en cadena. Queda como palanca de A/B, NO por defecto.
        // COBERTURA DEL PREWARM: TODOS los arboles conocidos, no solo el primero que pide.
        // MEDIDO (2026-10-18, `arboles=[...]`): el que pedia primero era el BARATO (13% del
        // tiempo de esquinas) y el CARO (87%) quedaba sin cobertura => hit rate EN TIEMPO ~10%
        // en vez de ~100%. La geometria (cellW/cellH/minYCell/countY) es de SETTINGS: vale para
        // todos los arboles, y `serve()` la valida igual antes de servir.
        if (PREWARM_BLOCKS > 0) {
            boolean cualquierPrewarm = false;
            for (OrganelliumDfClCompiler.Compiled c : OrganelliumGpuCornerCache.allCompiled()) {
                if (!PREWARMED.add(fuente(c))) {
                    continue; // ese arbol ya tiene su zona producida
                }
                int span = Math.max(1, PREWARM_BLOCKS / REGION_BLOCKS);
                LOGGER.info("[W-GPU region] PREWARM arbol={} span={} -> {}x{} regiones de ({},{})",
                        OrganelliumGpuDfKernels.keyOf(c), span, 2 * span + 1, 2 * span + 1, cx, cz);
                for (int dx = -span; dx <= span; dx++) {
                    for (int dz = -span; dz <= span; dz++) {
                        enqueueOne(c, cx + dx * REGION_BLOCKS, cz + dz * REGION_BLOCKS,
                                cellW, cellH, minYCell, countY);
                    }
                }
                cualquierPrewarm = true;
            }
            // [DELTA] (2026-10-21) El PREWARM ya no hace return: el pedido del arbol que se pide
            // se encola SIEMPRE (abajo). El return dejaba sin encolar a los arboles que no son
            // del corner-cache (los 5 fillers del coral): medido `miss: sin-lattice=118`.
            // Si no habia nada nuevo que prewarmear (todos ya cubiertos) se sigue al pedido
            // puntual de abajo: asi un arbol que se compila DESPUES se prewarmea en su 1er miss.
        }

        // [DELTA] (2026-10-21) EL PEDIDO VA PRIMERO. Antes, el PREWARM del corner-cache (los
        // arboles del camino G3 viejo, 1,4-3 s por region) consumia el turno y hacia `return` =>
        // el arbol PEDIDO (los 5 fillers del coral, 5-511 ms) NO se encolaba nunca: medido
        // `miss: sin-lattice=118` y `coral chunks=0 porCpu=625`.
        int lookahead = Integer.getInteger("organellium.gpu.region.lookahead", 0);
        if (lookahead <= 0) {
            enqueueOne(compiled, cx, cz, cellW, cellH, minYCell, countY);
        } else {
            for (int dx = -lookahead; dx <= lookahead; dx++) {
                for (int dz = -lookahead; dz <= lookahead; dz++) {
                    enqueueOne(compiled, cx + dx * REGION_BLOCKS, cz + dz * REGION_BLOCKS,
                            cellW, cellH, minYCell, countY);
                }
            }
        }
    }

    /**
     * [DELTA] (2026-10-22) S1: pide los N arboles de UNA celda en UN SOLO trabajo del pool.
     *
     * <p>POR QUE: los 5 fillers de una celda comparten las mismas coordenadas. Pedirlos por
     * separado construia los arrays 5 veces y, peor, repartia los 5 lattices en 5 tareas =>
     * `medula()` (que necesita los cinco) no podia servir la celda hasta la ultima. Medido antes:
     * `serv/celda=1`. Ahora la celda entra al pool como UNA unidad y sus 5 lattices aparecen
     * juntos.
     */
    public static void requestAll(java.util.List<OrganelliumDfClCompiler.Compiled> trees,
                                  int startX, int startZ, int cellW, int cellH,
                                  int minYCell, int countY) {
        requestAll(trees, startX, startZ, REGION_BLOCKS, REGION_BLOCKS,
                cellW, cellH, minYCell, countY);
    }

    /**
     * [DELTA] (2026-10-26) MULTI-REGION: pide TODAS las regiones que cubre una celda de
     * {@code spanX x spanZ} bloques (antes: una sola, la de su origen).
     *
     * <p>POR QUE (el bloqueante del B2): el lattice de una region tiene
     * {@code REGION_BLOCKS/cellW + 1} puntos por eje (17 con cellW=4), mientras una celda de
     * 128 bloques pide {@code spanX/cellW + 1} = 33. Con una sola region la celda nunca podia
     * servirse (MISS de tamano para siempre) => LADO=8 era imposible. Cada region se pide y se
     * guarda por separado (misma clave de siempre) y `servir` las cose.
     */
    public static void requestAll(java.util.List<OrganelliumDfClCompiler.Compiled> trees,
                                  int startX, int startZ, int spanX, int spanZ,
                                  int cellW, int cellH, int minYCell, int countY) {
        if (disabled || trees == null || trees.isEmpty()
                || cellW <= 0 || cellH <= 0 || countY <= 0 || spanX <= 0 || spanZ <= 0) {
            return;
        }
        int ox0 = originOf(startX);
        int oz0 = originOf(startZ);
        int ox1 = originOf(startX + spanX - 1);
        int oz1 = originOf(startZ + spanZ - 1);
        for (int ox = ox0; ox <= ox1; ox += REGION_BLOCKS) {
            for (int oz = oz0; oz <= oz1; oz += REGION_BLOCKS) {
                requestRegion(trees, ox, oz, cellW, cellH, minYCell, countY);
            }
        }
    }

    /**
     * [DELTA] (2026-10-26, ADR 0017) PRODUCIR EN LINEA: calcula las regiones que falten **en el hilo
     * que llama**, sin pasar por el POOL.
     *
     * <p>POR QUE: el POOL tiene 2 hilos para todo el JVM y la API esta partida en request/serve, asi
     * que `servir` devuelve false mientras el lattice no esta y el chunk se iba a vanilla (medido:
     * "pedido en curso" 679 veces, porCpu=716). El lattice es una evaluacion de ruido en GPU: algo
     * que CUALQUIER hilo puede calcular con sus recursos (cola, kernels y scratch por hilo). El pool
     * no aporta capacidad, solo asincronia.
     *
     * <p>NO DUPLICA GEOMETRIA a proposito: construye el mismo `Pedido` que el pool y llama al MISMO
     * `procesarOndaInterno`, que ya trocea y guarda. Extraer a mano xs/ys/zs es donde se cuela un
     * lattice con coordenadas corridas: terreno mal con aspecto correcto. (•_•)
     */
    public static void producirEnLinea(java.util.List<OrganelliumDfClCompiler.Compiled> trees,
                                       int startX, int startZ, int spanX, int spanZ,
                                       int cellW, int cellH, int minYCell, int countY) {
        if (disabled || trees == null || trees.isEmpty()
                || cellW <= 0 || cellH <= 0 || countY <= 0 || spanX <= 0 || spanZ <= 0) {
            return;
        }
        int ox0 = originOf(startX);
        int oz0 = originOf(startZ);
        int ox1 = originOf(startX + spanX - 1);
        int oz1 = originOf(startZ + spanZ - 1);
        java.util.List<OrganelliumDfClCompiler.Compiled> utiles =
                new java.util.ArrayList<>(trees.size());
        for (OrganelliumDfClCompiler.Compiled c : trees) {
            if (c != null && c.columnSlots == 0) {
                utiles.add(c);
            }
        }
        if (utiles.isEmpty()) {
            if (TRAZA.incrementAndGet() <= 4) {
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                        "[W-GPU region] EN LINEA: sin arboles utiles (todos con columnSlots != 0)"
                                + " de {}", trees.size());
            }
            return;
        }
        if (TRAZA_LINEA.incrementAndGet() <= 6) {
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                    "[W-GPU region] EN LINEA: {} arboles, region ({},{}) cw={} ch={} nY={}",
                    utiles.size(), ox0, oz0, cellW, cellH, countY);
        }
        for (int ox = ox0; ox <= ox1; ox += REGION_BLOCKS) {
            for (int oz = oz0; oz <= oz1; oz += REGION_BLOCKS) {
                boolean faltaAlguno = false;
                for (OrganelliumDfClCompiler.Compiled c : utiles) {
                    Map<Long, Lattice> perTree = REGIONS.get(fuente(c));
                    if (perTree == null || latDe(perTree, regionKey(ox, oz)) == null) {
                        faltaAlguno = true;
                        break;
                    }
                }
                if (!faltaAlguno) {
                    continue;
                }
                // [DELTA] (2026-10-26) COMPILAR EN SERIO, no `prepareAsync`. POR QUE (medido en
                // `run14`: celdas=0, porCpu=735, "sin lattice" en todas): `procesarOndaInterno`
                // DESCARTA el pedido si el programa del filler aun no esta compilado
                // (`prepareAsync` y sigue). Con el latido apagado nadie reintentaba, y el primer
                // fallo condenaba la celda a vanilla. Aqui se compila y se espera: es el hilo que
                // NECESITA el lattice, no un prefetch. (•_•)
                for (OrganelliumDfClCompiler.Compiled c : utiles) {
                    if (!OrganelliumGpuDfKernels.listo(c)) {
                        // [DELTA] (2026-10-26) NUNCA COMPILAR AQUI. `clBuildProgram` del arbol
                        // overworld tarda MINUTOS en este driver: con `prepare` sincrono el hilo de
                        // worldgen se queda dentro y la carga del mundo se atasca (medido: cliente
                        // clavado al 14 %). Se agenda y se sigue: los programas llegan por el
                        // precarga (ver `precalentarProgramas`) y mientras tanto el chunk espera su
                        // turno acotado. (￣ε￣＠)
                        OrganelliumGpuDfKernels.prepareAsync(c);
                    }
                    // [DELTA] (2026-10-26) CREAR EL BUZON DEL FILLER. `guardar` hace
                    // `REGIONS.get(fuente(c))` y si es null RETORNA EN SILENCIO ("eviction extrema")
                    // => calculabamos los ~15.000 puntos y los tirabamos (medido: 0/5 en REGIONS con
                    // las trazas del lattice en linea). Ese `computeIfAbsent` solo lo hacia
                    // `requestRegion`, o sea el pool. (o_O)
                    REGIONS.computeIfAbsent(fuente(c),
                            k -> new java.util.concurrent.ConcurrentHashMap<>());
                }
                procesarOndaInterno(java.util.List.of(
                        new Pedido(utiles, ox, oz, cellW, cellH, minYCell, countY)));
                if (TRAZA_LINEA.get() <= 6 || TRAZA_OK.incrementAndGet() <= 4) {
                    int dentro = 0;
                    for (OrganelliumDfClCompiler.Compiled c : utiles) {
                        Map<Long, Lattice> perTree = REGIONS.get(fuente(c));
                        if (perTree != null && latDe(perTree, regionKey(ox, oz)) != null) {
                            dentro++;
                        }
                    }
                    org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                            "[W-GPU region] EN LINEA tras calcular ({},{}): {}/{} arboles con"
                                    + " lattice en REGIONS", ox, oz, dentro, utiles.size());
                }
            }
        }
    }

    /** [DELTA] Pide UNA region (el cuerpo de siempre, ahora por region). */
    private static void requestRegion(java.util.List<OrganelliumDfClCompiler.Compiled> trees,
                                      int originX, int originZ, int cellW, int cellH,
                                      int minYCell, int countY) {
        long key = regionKey(originX, originZ);
        java.util.List<OrganelliumDfClCompiler.Compiled> faltan =
                new java.util.ArrayList<>(trees.size());
        for (OrganelliumDfClCompiler.Compiled c : trees) {
            if (c == null || c.columnSlots != 0) {
                continue; // el col-cache es por chunk: una region no puede usarlo (ver cabecera)
            }
            Map<Long, Lattice> perTree = REGIONS.computeIfAbsent(fuente(c),
                    k -> new java.util.concurrent.ConcurrentHashMap<>());
            if (perTree.containsKey(key)) {
                PASADAS_YA_ESTA.incrementAndGet();
                continue; // ya servido
            }
            Set<Long> inflight = INFLIGHT.computeIfAbsent(fuente(c),
                    f -> ConcurrentHashMap.newKeySet());
            if (!inflight.add(key)) {
                PASADAS_EN_VUELO.incrementAndGet();
                continue; // ya en vuelo
            }
            faltan.add(c);
        }
        if (faltan.isEmpty()) {
            return;
        }
        if (inflightCount() > MAX_INFLIGHT) {
            for (OrganelliumDfClCompiler.Compiled c : faltan) {
                Set<Long> s = INFLIGHT.get(fuente(c));
                if (s != null) {
                    s.remove(key);
                }
            }
            // [DELTA] FLANCO 5: el descarte era SILENCIOSO (medido drops=1935 sin una sola linea).
            long total = requestsDropped.addAndGet(faltan.size());
            if (total / 200 != (total - faltan.size()) / 200) {
                LOGGER.info("[W-GPU region] COLA LLENA: {} pedidos descartados (max={}, enVuelo={})",
                        total, MAX_INFLIGHT, inflightCount());
            }
            return;
        }
        // [DELTA] (2026-10-22) ONDA: la celda NO se procesa sola, se ENCOLA para el siguiente lote.
        // POR QUE (el punto arquitectonico): la arquitectura permite evaluar el arbol en los
        // puntos que queramos, pero estabamos gastando 5 dispatches por celda. Una onda de 8
        // celdas = 5 dispatches para 8 celdas => 0,63 por celda (8x menos), que es lo que sube la
        // capacidad de ~13 a ~100 celdas por ventana sin tocar el compilador. (＾▽＾)
        ONDA.add(new Pedido(faltan, originX, originZ, cellW, cellH, minYCell, countY));
        if (ONDA_ACTIVA.compareAndSet(false, true)) {
            POOL.execute(OrganelliumGpuRegionProducer::onda);
        }
    }

    /** [DELTA] Una celda pedida, esperando su onda. */
    private static final class Pedido {
        final java.util.List<OrganelliumDfClCompiler.Compiled> arboles;
        final int originX;
        final int originZ;
        final int cellW;
        final int cellH;
        final int minYCell;
        final int countY;

        Pedido(java.util.List<OrganelliumDfClCompiler.Compiled> arboles, int originX, int originZ,
               int cellW, int cellH, int minYCell, int countY) {
            this.arboles = arboles;
            this.originX = originX;
            this.originZ = originZ;
            this.cellW = cellW;
            this.cellH = cellH;
            this.minYCell = minYCell;
            this.countY = countY;
        }

        long clave() {
            return regionKey(originX, originZ);
        }
    }

    /** Celdas esperando onda. */
    private static final java.util.Queue<Pedido> ONDA =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** Hay un consumidor de ondas corriendo (evita encolar dos veces el mismo drenaje). */
    private static final java.util.concurrent.atomic.AtomicBoolean ONDA_ACTIVA =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** Celdas por onda: el lote. Gate `organellium.gpu.region.onda`. */
    private static final int MAX_CELDAS_POR_ONDA =
            Math.max(1, Integer.getInteger("organellium.gpu.region.onda", 8));

    private static void onda() {
        try {
            while (true) {
                // [DELTA] (2026-10-22) OJO - AQUI HUBO UN "YIELD" Y ERA UN CICLO DE DEPENDENCIA.
                // Se hizo que la onda esperase mientras hubiera un cuadro en vuelo (para que la
                // ruta critica no quedase detras de 40 kernels). MEDIDO: servidas=0/0/0 y -19,8%.
                // MOTIVO: `producir()` EMPIEZA pidiendo el lattice (`sesion.medula()`), asi que
                // bloquear la onda bloquea justo lo que el cuadro espera. La prioridad NO se puede
                // resolver con contadores y sleeps: hace falta UN despachador de la GPU con
                // prioridad real (una cola, un consumidor). Queda `CUADROS_EN_VUELO` como SONDA.
                java.util.List<Pedido> lote = new java.util.ArrayList<>(MAX_CELDAS_POR_ONDA);
                Pedido p;
                while (lote.size() < MAX_CELDAS_POR_ONDA && (p = ONDA.poll()) != null) {
                    lote.add(p);
                }
                if (lote.isEmpty()) {
                    return;
                }
                procesarOnda(lote);
            }
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU region] onda fallo: {}", t.toString());
        } finally {
            ONDA_ACTIVA.set(false);
            if (!ONDA.isEmpty() && ONDA_ACTIVA.compareAndSet(false, true)) {
                POOL.execute(OrganelliumGpuRegionProducer::onda);
            }
        }
    }

    /**
     * [DELTA] Procesa un lote: UN dispatch por arbol para TODAS las celdas de la onda.
     *
     * <p>Las celdas se agrupan por geometria (en la practica un solo grupo: mismo mundo) y las
     * coordenadas se concatenan. El kernel ya acepta puntos arbitrarios, asi que no hay nada que
     * compilar de nuevo; el resultado se trocea por celda en offsets regulares.
     */
    private static void procesarOnda(java.util.List<Pedido> lote) {
        // [DELTA] (2026-10-22) LA ONDA NO PUEDE DEJAR CLAVES PEGADAS EN INFLIGHT.
        // Antes el finally que las libera estaba DENTRO y solo cubria el bucle de evaluacion: si
        // algo fallaba montando las coordenadas, las claves del pedido se quedaban en INFLIGHT
        // para siempre => `requestAll` de esas celdas salia siempre por `faltan.isEmpty()` y NUNCA
        // se volvian a pedir. Encaja con lo medido: `drops=0` (ni se llega al chequeo de cola),
        // `regiones=5` (solo la primera celda) y `sin_lattice=2194-3947` (el Corazon reintentando).
        try {
            procesarOndaInterno(lote);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU region] onda fallo ({}); se liberan las claves del lote",
                    t.toString());
        } finally {
            for (Pedido q : lote) {
                for (OrganelliumDfClCompiler.Compiled c : q.arboles) {
                    Set<Long> s = INFLIGHT.get(fuente(c));
                    if (s != null) {
                        s.remove(q.clave());
                    }
                }
            }
        }
    }

    private static void procesarOndaInterno(java.util.List<Pedido> lote) {
        Pedido base = null;
        java.util.List<Pedido> mismo = new java.util.ArrayList<>(lote.size());
        java.util.List<Pedido> otros = new java.util.ArrayList<>(lote.size());
        for (Pedido q : lote) {
            if (base == null) {
                base = q;
                mismo.add(q);
            } else if (q.cellW == base.cellW && q.cellH == base.cellH
                    && q.minYCell == base.minYCell && q.countY == base.countY) {
                mismo.add(q);
            } else {
                otros.add(q); // geometria distinta: se reencola (no deberia pasar en un mundo)
            }
        }
        for (Pedido q : otros) {
            ONDA.add(q);
        }
        if (mismo.isEmpty()) {
            return;
        }
        int cw = base.cellW;
        int ch = base.cellH;
        int minY = base.minYCell;
        int nY = base.countY + 1;
        int nX = REGION_BLOCKS / Math.max(1, cw) + 1;
        int n = nX * nX * nY;
        int celdas = mismo.size();
        // Coordenadas de TODAS las celdas de la onda, una detras de otra.
        int[] xs = new int[n * celdas];
        int[] ys = new int[n * celdas];
        int[] zs = new int[n * celdas];
        int y0 = minY * ch;
        for (int ci = 0; ci < celdas; ci++) {
            Pedido q = mismo.get(ci);
            int idx = ci * n;
            for (int j = 0; j < nY; j++) {
                int y = y0 + j * ch;
                for (int k = 0; k < nX; k++) {
                    int z = q.originZ + k * cw;
                    for (int i = 0; i < nX; i++) {
                        xs[idx] = q.originX + i * cw;
                        ys[idx] = y;
                        zs[idx] = z;
                        idx++;
                    }
                }
            }
        }
        // Union de arboles de la onda (normalmente los 5 de siempre).
        java.util.List<OrganelliumDfClCompiler.Compiled> arboles = new java.util.ArrayList<>(8);
        for (Pedido q : mismo) {
            for (OrganelliumDfClCompiler.Compiled c : q.arboles) {
                if (c != null && !arboles.contains(c)) {
                    arboles.add(c);
                }
            }
        }
        {
            // [DELTA] (2026-10-22) TODOS los arboles de la onda en UNA pasada: coordenadas subidas
            // una vez, N kernels encolados y UN clFinish (antes: 5 finish por celda).
            java.util.List<OrganelliumDfClCompiler.Compiled> listos = new java.util.ArrayList<>(arboles.size());
            for (OrganelliumDfClCompiler.Compiled c : arboles) {
                if (OrganelliumGpuDfKernels.listo(c)) {
                    listos.add(c);
                } else {
                    OrganelliumGpuDfKernels.prepareAsync(c);
                }
            }
            if (!listos.isEmpty()) {
                // La onda es PREFETCH: entra con prioridad menor que el cuadro. (•_•)
                int prioAnterior = OrganelliumGpuDispatcher.entrarEsqueleto();
                java.util.List<double[]> outs;
                try {
                    outs = OrganelliumGpuDfKernels.evalTreesMany(
                            listos, xs, ys, zs, base.originX, base.originZ, cw, y0);
                } finally {
                    OrganelliumGpuDispatcher.salir(prioAnterior);
                }
                if (outs == null) {
                    for (OrganelliumDfClCompiler.Compiled c : listos) {
                        trocear(c, OrganelliumGpuDfKernels.evalTree(c, xs, ys, zs,
                                        base.originX, base.originZ, cw, y0),
                                mismo, cw, ch, minY, nY, nX, n);
                    }
                } else {
                    for (int ti = 0; ti < listos.size(); ti++) {
                        trocear(listos.get(ti), outs.get(ti), mismo, cw, ch, minY, nY, nX, n);
                    }
                }
            }
        }
    }

    /** [DELTA] Trocea la salida de una onda (n puntos por celda, en orden) en lattices. */
    private static void trocear(OrganelliumDfClCompiler.Compiled c, double[] out,
                                java.util.List<Pedido> mismo, int cw, int ch, int minY,
                                int nY, int nX, int n) {
        if (out == null || out.length != n * mismo.size()) {
            if (out != null) {
                LOGGER.warn("[W-GPU region] onda: tamano {} (esperado {}) arbol={}",
                        out.length, n * mismo.size(), OrganelliumGpuDfKernels.keyOf(c));
            }
            return;
        }
        for (int ci = 0; ci < mismo.size(); ci++) {
            Pedido q = mismo.get(ci);
            if (!q.arboles.contains(c)) {
                continue;
            }
            double[] vals = new double[n];
            System.arraycopy(out, ci * n, vals, 0, n);
            guardar(c, q.originX, q.originZ, cw, ch, minY, nY, q.clave(), vals, n, nX);
        }
    }

    /** [DELTA] Guarda un lattice ya evaluado (comun a la onda y al camino de una celda). */
    private static void guardar(OrganelliumDfClCompiler.Compiled compiled,
                                int originX, int originZ, int cellW, int cellH,
                                int minYCell, int nY, long key,
                                double[] out, int n, int nX) {
        int y0 = minYCell * cellH;
        Lattice lat = new Lattice(out, originX, originZ, y0, cellW, cellH,
                nX, nX, nY, minYCell, nY - 1);
        Map<Long, Lattice> perTree = REGIONS.get(fuente(compiled));
        if (perTree == null) {
            return; // eviction extrema: no hay donde guardar
        }
        perTree.put(key, lat);
        if (perTree.size() > MAX_REGIONS_PER_FILLER) {
            // [DELTA] (2026-10-26) DESALOJO POR USO, no "la mitad arbitraria".
            // POR QUE (fallo silencioso medido): `keySet().iterator()` de un ConcurrentHashMap no
            // tiene orden: se tiraban regiones AL AZAR, incluidas las que una celda estaba a punto
            // de servir => esa celda se iba a vanilla y el vecino era coral => frontera visible
            // (alturas/superficie distintas) sin un solo error. Ahora se tira la mitad MENOS usada
            // (`ultimoUso`, que `serve` refresca sin monitor).
            java.util.List<Map.Entry<Long, Lattice>> entradas =
                    new java.util.ArrayList<>(perTree.entrySet());
            entradas.sort(java.util.Comparator.comparingLong(e -> e.getValue().ultimoUso));
            int toDrop = entradas.size() - MAX_REGIONS_PER_FILLER / 2;
            for (int d = 0; d < toDrop && d < entradas.size(); d++) {
                Lattice fuera = perTree.remove(entradas.get(d).getKey());
                if (fuera != null) {
                    fuera.liberar();   // [DELTA] C3: no dejar VRAM huerfana (x_x)
                }
            }
        }
        long total = regionsProduced.incrementAndGet();
        elementsProduced.addAndGet(n);
        if (total <= 8 || total % 50 == 0) {
            LOGGER.info("[W-GPU region] #{} lattice region({},{}) arbol={} n={} | {}",
                    total, originX, originZ, OrganelliumGpuDfKernels.keyOf(compiled), n, report());
        }
    }

    private static void enqueueOne(OrganelliumDfClCompiler.Compiled compiled,
                                   int originX, int originZ, int cellW, int cellH,
                                   int minYCell, int countY) {
        long key = regionKey(originX, originZ);

        Map<Long, Lattice> perTree = REGIONS.computeIfAbsent(fuente(compiled),
                k -> new java.util.concurrent.ConcurrentHashMap<>());
        if (perTree.containsKey(key)) {
            sonda("ENCOLAR ya-esta", compiled, originX << 4, originZ << 4,
                    "region(" + originX + "," + originZ + ")");
            return; // ya servido: nada que producir
        }

        Set<Long> inflight = INFLIGHT.computeIfAbsent(fuente(compiled), f -> ConcurrentHashMap.newKeySet());
        int totalInflight = inflightCount();
        if (totalInflight >= MAX_INFLIGHT) {
            requestsDropped.incrementAndGet();
            sonda("ENCOLAR sin-turno", compiled, originX << 4, originZ << 4,
                    "enVuelo=" + totalInflight + " max=" + MAX_INFLIGHT);
            return;
        }
        if (!inflight.add(key)) {
            sonda("ENCOLAR ya-en-vuelo", compiled, originX << 4, originZ << 4, "");
            return; // ya esta en vuelo
        }
        sonda("ENCOLAR ok", compiled, originX << 4, originZ << 4,
                "region(" + originX + "," + originZ + ")");

        final int ox = originX, oz = originZ, cw = cellW, ch = cellH;
        final int minY = minYCell, nY = countY + 1;
        POOL.execute(() -> {
            try {
                produce(compiled, ox, oz, cw, ch, minY, nY, key);
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU region] produccion fallo (region {},{}, arbol {}): {}",
                        ox, oz, OrganelliumGpuDfKernels.keyOf(compiled), t.toString());
            } finally {
                Set<Long> s = INFLIGHT.get(fuente(compiled));
                if (s != null) {
                    s.remove(key);
                }
            }
        });
    }

    /** Una llamada de kernel por region+arbol. Corre SIEMPRE en hilos del POOL. */
    private static void produce(OrganelliumDfClCompiler.Compiled compiled,
                                int originX, int originZ, int cellW, int cellH,
                                int minYCell, int nY, long key) {
        // Lattice: del origen de la region al borde +1 columna (los chunks vecinos COMPARTEN
        // la columna del borde => 17, no 20). x = x0 + i*cellW, y = minYCell*cellH + j*cellH.
        int nX = REGION_BLOCKS / cellW + 1;
        int nZ = nX;
        int n = nX * nZ * nY;
        int[] xs = new int[n];
        int[] ys = new int[n];
        int[] zs = new int[n];
        int idx = 0;
        int y0 = minYCell * cellH;
        for (int j = 0; j < nY; j++) {
            int y = y0 + j * cellH;
            for (int k = 0; k < nZ; k++) {
                int z = originZ + k * cellW;
                for (int i = 0; i < nX; i++) {
                    xs[idx] = originX + i * cellW;
                    ys[idx] = y;
                    zs[idx] = z;
                    idx++;
                }
            }
        }
        produceOne(compiled, originX, originZ, cellW, cellH, minYCell, nY, key,
                xs, ys, zs, n);
    }

    /**
     * [DELTA] (2026-10-22) S1: una evaluacion para UN arbol con los arrays YA construidos.
     *
     * <p>POR QUE: los 5 fillers de una celda comparten EXACTAMENTE las mismas coordenadas
     * (14.161 puntos x 3 ints = 170 KB por filler). Construirlos 5 veces y lanzar 5 tareas
     * separadas en el pool costaba 4 construcciones de arrays de mas y, sobre todo, hacia que los
     * 5 lattices de la celda llegaran ESCALONADOS: `medula()` necesita LOS CINCO, asi que la
     * celda no se podia servir hasta la ultima tarea (medido antes de S3-a: serv/celda=1).
     */
    private static void produceOne(OrganelliumDfClCompiler.Compiled compiled,
                                   int originX, int originZ, int cellW, int cellH,
                                   int minYCell, int nY, long key,
                                   int[] xs, int[] ys, int[] zs, int n) {
        // [DELTA] (2026-10-21) PREPARAR EL PROGRAMA. Sin esto `evalTree` devuelve NULL (no hay
        // programa construido para ese arbol) y la region se descarta EN SILENCIO: el coral
        // pedia esqueletos que nunca llegaban (medido en el smoke: 289 chunks sin una sola
        // celda servida). `prepare` BLOQUEA (minutos en el primer build) => va en el hilo del
        // productor (aqui), NUNCA en el worker del worldgen; despues queda en la cache de disco.
        if (PREPARADOS.add(fuente(compiled))) {
            try {
                OrganelliumGpuDfKernels.prepare(compiled);
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU region] prepare fallo (arbol {}): {}",
                        OrganelliumGpuDfKernels.keyOf(compiled), t.toString());
            }
        }
        // La geometria del lattice se REPITE aqui a proposito: `produceOne` tambien se llama con
        // arrays compartidos y no debe depender de los locales del que los construyo. (âŒ’â€¿âŒ’)
        int nX = REGION_BLOCKS / cellW + 1;
        int nZ = nX;
        int y0 = minYCell * cellH;
        var t0 = System.nanoTime();
        double[] out = OrganelliumGpuDfKernels.evalTree(compiled, xs, ys, zs,
                originX, originZ, cellW, minYCell * cellH);
        if (out == null || out.length != n) {
            LOGGER.warn("[W-GPU region] evalTree devolvio {} (esperado {}) - region {},{}, descartada",
                    out == null ? "null" : out.length, n, originX, originZ);
            return;
        }

        Lattice lat = new Lattice(out, originX, originZ, y0, cellW, cellH,
                nX, nZ, nY, minYCell, nY - 1);
        Map<Long, Lattice> perTree = REGIONS.get(fuente(compiled));
        if (perTree == null) {
            return; // eviction extrema: no hay donde guardar
        }
        perTree.put(key, lat);
        // Eviction GRUESA y lock-free (antes: LRU con monitor global). Un descarte solo cuesta
        // un miss (el consumer cae a vanilla y el productor lo rehace): la precision del LRU
        // no valia un lock en la ruta critica.
        if (perTree.size() > MAX_REGIONS_PER_FILLER) {
            var it = perTree.keySet().iterator();
            int toDrop = perTree.size() - MAX_REGIONS_PER_FILLER / 2;
            while (toDrop-- > 0 && it.hasNext()) {
                it.next();
                it.remove();
            }
        }

        long total = regionsProduced.incrementAndGet();
        elementsProduced.addAndGet(n);
        if (total <= 8 || total % 50 == 0) {
            LOGGER.info("[W-GPU region] #{} lattice region({},{}) arbol={} n={} en {} ms | {}",
                    total, originX, originZ, OrganelliumGpuDfKernels.keyOf(compiled), n,
                    (System.nanoTime() - t0) / 1_000_000, report());
        }
    }

    /** Telemetria (el harness la reporta; sin instrumentos no se puede juzgar). */
    public static String report() {
        StringBuilder sb = new StringBuilder(String.format(
                "regiones=%d servidos=%d elementos=%d enVuelo=%d descartadas=%d | miss: ",
                regionsProduced.get(), regionsServed.get(), elementsProduced.get(),
                inflightCount(), requestsDropped.get()));
        for (int i = 0; i < MISS.length; i++) {
            sb.append(MISS_REASONS[i]).append('=').append(MISS[i].get()).append(' ');
        }
        return sb.toString();
    }

    /** [DELTA] La CLAVE de la cache: la FUENTE del arbol, no la identidad del objeto.
    /** El mismo arbol puede compilarse DOS veces (el camino viejo y el coral) => dos objetos
    /** con la MISMA fuente: indexar por identidad hacia que el productor guardara en un mapa
    /** y medula() buscara en otro (mapa=0 con el arbol produciendose 7 veces, medido). */
    private static String fuente(OrganelliumDfClCompiler.Compiled c) {
        return OrganelliumGpuDfKernels.keyOf(c);
    }

    private static int inflightCount() {
        int n = 0;
        for (Set<Long> s : INFLIGHT.values()) {
            n += s.size();
        }
        return n;
    }
}
