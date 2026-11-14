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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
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
import team.visceral.organellium.glue.config.OrganelliumFlags;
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

    /** [DELTA] Bytes por vena del bloque de parametros: 8 ints + 6 doubles + 2 longs. (o_-) */
    public static final int PASO_P = PASO_I * 4 + PASO_D * 8 + PASO_L * 8;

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
     * ~20. **SUPERADO EL 2026-11-13** por el techo medido (ver `TECHO_CENSO`): la formula
     * `8 + size*size/3` reservaba 2-3 veces lo que la vena usa, y como la lectura trae la capacidad
     * entera, ese aire se pagaba en bytes. (o_-)
     */
    /**
     * [DELTA] (2026-11-13) LANES POR VENA: uno por esfera. Es la deserializacion. (^o^)
     */
    public static final int LANES = 64;

    /**
     * [DELTA] (2026-11-13) EL TECHO POR TALLA, MEDIDO (el sobreleido era la mitad de la lectura).
     *
     * <p>`capPara` reservaba `8 + size*size/3` (371 celdas para la de 33, 1024 para la de 64) y la
     * lectura de vuelta trae la CAPACIDAD ENTERA de cada vena, no lo que uso: medido en el juego,
     * 3,18 KB por vena para 1,7 KB de celdas. El censo de `MenasGpuParityTest` (4096 semillas por
     * talla, contadas en el DEVICE, que es quien decide el desborde) da el maximo real: 3->4,
     * 4->5, 7->10, 8->10, 9->13, 10->16, 17->33, 33->142, 64->788. Aqui va ese maximo con un 35 %
     * de aire mas 4. La cola es CERRADA (p99.9 == max en las nueve tallas), asi que el aire es
     * margen, no adorno; y una talla NO censada (un mod) sigue con la formula vieja, que solo
     * puede reservar de mas. Si una vena pasara el techo se declina y la CPU la recalcula: el techo
     * se queda corto en VELOCIDAD, nunca en correccion. (^o^)</p>
     */
    private static final int[] TECHO_CENSO = new int[65];

    /** [DELTA] (2026-11-13) Interruptor del techo censado: el test lo apaga para el A/B pareado. (o_-) */
    public static volatile boolean CAP_CENSO = true;

    static {
        int[][] medido = {{3, 4}, {4, 5}, {7, 10}, {8, 10}, {9, 13}, {10, 16}, {17, 33},
                          {33, 142}, {64, 788}};
        for (int[] par : medido) {
            TECHO_CENSO[par[0]] = par[1] * 135 / 100 + 4;
        }
    }

    public static int capPara(int size) {
        int techo = 0;
        if (CAP_CENSO && size > 0 && size < TECHO_CENSO.length) {
            techo = TECHO_CENSO[size];
        }
        if (techo == 0) {
            techo = 8 + size * size / 3;
        }
        return Math.max(16, Math.min(CAP_POR_VENA, techo));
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

    /**
     * [DELTA] (2026-11-13) EL DESGLOSE DEL DESPACHO, en tres tramos de RELOJ DE HOST. Sin esto un
     * `esperaMs` de 1,19 ms solo dice que se espero, no a que:
     *
     * <p>- `escrituraNs`: params + metas + los `clSetKernelArg` + el encolado del NDRange.
     * - `lecturaNs`: la lectura BLOQUEANTE, que mezcla "el kernel termina" con "los bytes llegan".
     * - `transferNs`: una SEGUNDA lectura identica con el device ya OCIOSO (solo la enciende el
     * test). Es lo que separa la espera del kernel de la copia por PCIe. (o_-)</p>
     */
    private static final AtomicLong escrituraNs = new AtomicLong();
    private static final AtomicLong lecturaNs = new AtomicLong();
    private static final AtomicLong transferNs = new AtomicLong();
    /** [DELTA] (2026-11-13) El trabajo de HOST despues de la lectura (deshacer el intercalado). (o_-) */
    private static final AtomicLong hostNs = new AtomicLong();

    /** [DELTA] Venas despachadas: el denominador de KB/vena y celdas/vena. (o_-) */
    private static final AtomicLong venasLote = new AtomicLong();
    /** [DELTA] Reasignaciones de buffers del taller (ver `reAsignaciones()`). (o_-) */
    private static final AtomicLong reAsignaciones = new AtomicLong();

    /** [DELTA] (2026-11-13) Sonda de la transferencia. La enciende el TEST, no un `-D`. (x_x) */
    public static volatile boolean SONDA_TRANSFER = false;

    public static long leerBytes() {
        return leerBytes.get();
    }

    /** [DELTA] (2026-11-13) Tramos del despacho en ns (ver el comentario de los contadores). (o_-) */
    public static long escrituraNs() {
        return escrituraNs.get();
    }

    public static long lecturaNs() {
        return lecturaNs.get();
    }

    public static long transferNs() {
        return transferNs.get();
    }

    /** [DELTA] (2026-11-13) Lo que cuesta, en el HOST, deshacer el intercalado de las celdas. (o_-) */
    public static long hostNs() {
        return hostNs.get();
    }

    public static long venasDespachadas() {
        return venasLote.get();
    }

    /**
     * [DELTA] (2026-11-13) Cuantas veces el taller ha tenido que REASIGNAR un buffer de device. Si
     * esto sube en el camino caliente, el lote no tiene tamano estable y cada despacho paga una
     * creacion nativa. El taller crece por duplicacion, asi que deberia quedarse quieto tras el
     * arranque: este contador es la prueba, no la suposicion. (o_-)
     */
    public static long reAsignaciones() {
        return reAsignaciones.get();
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
        // [DELTA] (2026-11-13) UNA peticion NULA NO PUEDE ENVENENAR EL LOTE. El contrato ya dice
        // que `null` en la SALIDA significa "esta vena la hace la CPU" (`peticionDe` devuelve null
        // para las menas con `discardChanceOnAirExposure`, que el kernel no puede resolver), asi
        // que se respeta en la ENTRADA. Sin esto, un solo null dentro de la tanda del despachador
        // tumbaba el worldgen de los OCHO hilos con un NPE al calcular el prefijo: paso medido, y
        // el sintoma fue un crash del servidor entero por UNA vena de aire. (x_x)
        List<Peticion> utiles = peticiones;
        boolean hayNulos = false;
        for (int i = 0; i < peticiones.size(); i++) {
            if (peticiones.get(i) == null) {
                hayNulos = true;
                break;
            }
        }
        if (hayNulos) {
            utiles = new ArrayList<>(peticiones.size());
            for (Peticion p : peticiones) {
                if (p != null) {
                    utiles.add(p);
                }
            }
            if (utiles.isEmpty()) {
                List<int[]> soloNulos = new ArrayList<>(peticiones.size());
                for (int i = 0; i < peticiones.size(); i++) {
                    soloNulos.add(null);
                }
                return soloNulos;
            }
        }
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (dev == null || !dev.isAvailable()) {
            return null;
        }
        long prog = programa(dev);
        if (prog == 0) {
            return null;
        }
        List<int[]> crudo;
        if (utiles.size() <= MAX_LOTE) {
            crudo = producirTramo(dev, prog, utiles, mundoMinY, mundoMaxY);
        } else {
            crudo = new ArrayList<>(utiles.size());
            for (int i = 0; i < utiles.size(); i += MAX_LOTE) {
                List<Peticion> trozo = utiles.subList(i, Math.min(utiles.size(), i + MAX_LOTE));
                List<int[]> parte = producirTramo(dev, prog, trozo, mundoMinY, mundoMaxY);
                if (parte == null) {
                    return null;
                }
                crudo.addAll(parte);
            }
        }
        if (crudo == null || !hayNulos) {
            return crudo;
        }
        // se devuelven los mismos huecos, en el mismo orden: `null` por vena nula
        List<int[]> todo = new ArrayList<>(peticiones.size());
        int j = 0;
        for (int i = 0; i < peticiones.size(); i++) {
            todo.add(peticiones.get(i) == null ? null : crudo.get(j++));
        }
        return todo;
    }

    // ------------------------------------------------------------------ despachador unico

    /**
     * [DELTA] (2026-11-13) EL DESPACHADOR UNICO: UNA sumision para TODOS los hilos de worldgen.
     *
     * <p><b>QUE ARREGLA, MEDIDO</b>: el coste de un despacho NO es el device, es CRUZAR EL CERROJO
     * DEL DRIVER. Con el device ocioso, un lote de 5 venas cuesta 0,15 ms; con OCHO hilos llamando a
     * la vez pasa a 0,88-1,14 ms (8x), y el throughput AGREGADO se queda clavado en ~7 despachos/ms
     * -el de UN hilo-, o sea que no sube al anadir hilos: es serializacion, no cola del device-.
     * (MenasGpuParityTest: `8 hilos a la vez`.)
     *
     * <p><b>Y LO QUE CUESTA UNA SUMISION CON LA CARGA DE TODOS DENTRO</b>: 40 venas en UNA llamada
     * cuestan 0,121 ms y 80 cuestan 0,117 (plano: el precio es FIJO, no por vena). Los mismos 40
     * repartidos en 8 sumisiones cuestan 7,0 ms. Por eso fusionar no es una optimizacion marginal:
     * es la diferencia entre pagar 8 veces el cerrojo y pagarlo una. (^o^)
     *
     * <p><b>COMO</b>: un hilo dueno de la cola. Los workers meten su encargo, se duermen en un
     * `CountDownLatch` y el dueno saca TODO lo pendiente de golpe, lo concatena y hace UNA llamada a
     * {@link #producirDirecto}. El resultado se reparte por encargo. No hace falta ventana de
     * espera: los que llegan durante una sumision (0,12-0,3 ms) se atienden en la siguiente ronda.
     *
     * <p><b>DETERMINISMO</b>: cada vena se resuelve sola (el kernel no comparte estado entre venas
     * salvo el BitSet `__local` de SU grupo de trabajo), asi que el tamano del lote no cambia una
     * sola celda. La puerta dice `difs=0` con 256 venas, y este camino solo cambia CUANTAS van juntas.
     *
     * <p><b>RIESGO DECLARADO</b>: si el dueno muere, se cae al camino directo (que es el de hoy) y se
     * apaga solo. Kill switch: `-Dorganellium.menas.despacho=false`. (o_-)
     */
    public static final boolean DESPACHO =
            OrganelliumFlags.getBoolean("organellium.menas.despacho", true);

    /** Un encargo de un worker: sus venas y donde se deja el resultado. (o_-) */
    private static final class Encargo {
        final List<Peticion> venas;
        final int minY;
        final int maxY;
        final CountDownLatch listo = new CountDownLatch(1);
        volatile List<int[]> resultado;
        volatile Throwable error;

        Encargo(List<Peticion> venas, int minY, int maxY) {
            this.venas = venas;
            this.minY = minY;
            this.maxY = maxY;
        }
    }

    private static final ArrayDeque<Encargo> PENDIENTES = new ArrayDeque<>();
    /** El cerrojo de la COLA (no del driver): solo se tiene para sacar la tanda. (o_-) */
    private static final Object CERROJO = new Object();
    private static volatile boolean despachadorCaido;

    private static final AtomicLong sumisiones = new AtomicLong();
    private static final AtomicLong encargos = new AtomicLong();
    private static final AtomicLong fusionadas = new AtomicLong();

    /** Arranca el hilo dueno la PRIMERA vez que alguien lo necesita (no al cargar la clase). (o_-) */
    private static final class Arranque {
        static {
            Thread t = new Thread(MenasGpu::bucleDespachador, "organellium-menas-despacho");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY + 1);
            t.start();
        }

        static void tocar() {
            // el efecto es la inicializacion de la clase; nada que devolver
        }
    }

    /**
     * [DELTA] (2026-11-13) La entrada BATCHEADA: el worker entrega sus venas y espera. Devuelve lo
     * mismo que {@link #producirDirecto} (mismo tamano, `null` por vena declinada, `null` la lista
     * entera si no hay device), asi que es intercambiable sin tocar al llamador. (o_-)
     */
    public static List<int[]> producir(List<Peticion> peticiones, int mundoMinY, int mundoMaxY) {
        if (!DESPACHO || peticiones == null || peticiones.isEmpty() || despachadorCaido) {
            return producirDirecto(peticiones, mundoMinY, mundoMaxY);
        }
        // el dueno NUNCA se encola a si mismo (seria un abrazo mortal)
        if (Thread.currentThread().getName().startsWith("organellium-menas-despacho")) {
            return producirDirecto(peticiones, mundoMinY, mundoMaxY);
        }
        Arranque.tocar();
        encargos.incrementAndGet();
        Encargo e = new Encargo(peticiones, mundoMinY, mundoMaxY);
        synchronized (CERROJO) {
            PENDIENTES.addLast(e);
            CERROJO.notify();
        }
        boolean interrumpido = false;
        while (true) {
            try {
                e.listo.await();
                break;
            } catch (InterruptedException ie) {
                // se sigue esperando: el resultado ya esta en camino y abandonar lo perderia
                interrumpido = true;
            }
        }
        if (interrumpido) {
            Thread.currentThread().interrupt();
        }
        if (e.error != null) {
            if (e.error instanceof RuntimeException r) {
                throw r;
            }
            if (e.error instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException(e.error);
        }
        return e.resultado;
    }

    /** [DELTA] El hilo dueno: saca la tanda entera y la atiende de una vez. (o_o) */
    private static void bucleDespachador() {
        while (true) {
            List<Encargo> tanda;
            synchronized (CERROJO) {
                while (PENDIENTES.isEmpty()) {
                    try {
                        CERROJO.wait();
                    } catch (InterruptedException ie) {
                        despachadorCaido = true;
                        return;
                    }
                }
                tanda = new ArrayList<>(PENDIENTES);
                PENDIENTES.clear();
            }
            try {
                atender(tanda);
            } catch (Throwable t) {
                // el dueno NO puede morir con encargos sin entregar: serian esperas eternas
                LOGGER.warn("[menas] despacho: fallo atendiendo {} encargos ({})", tanda.size(),
                        t.toString());
                entregar(tanda, null, t);
            }
        }
    }

    /**
     * [DELTA] (2026-11-13) Fusiona los encargos de la tanda en UNA sumision. Se agrupa por
     * `(minY, maxY)` porque `producirDirecto` recorta por mundo: en un mundo dado son iguales, pero
     * no se asume. (o_-)
     */
    private static void atender(List<Encargo> tanda) {
        Map<Long, List<Encargo>> grupos = new LinkedHashMap<>();
        for (Encargo e : tanda) {
            long clave = ((long) e.minY << 32) ^ (e.maxY & 0xFFFFFFFFL);
            grupos.computeIfAbsent(clave, k -> new ArrayList<>()).add(e);
        }
        for (List<Encargo> grupo : grupos.values()) {
            int total = 0;
            for (Encargo e : grupo) {
                total += e.venas.size();
            }
            List<Peticion> todas = new ArrayList<>(total);
            for (Encargo e : grupo) {
                todas.addAll(e.venas);
            }
            List<int[]> res = null;
            Throwable error = null;
            try {
                res = producirDirecto(todas, grupo.get(0).minY, grupo.get(0).maxY);
            } catch (Throwable t) {
                error = t;
            }
            sumisiones.incrementAndGet();
            if (error != null || res == null) {
                entregar(grupo, null, error);
                continue;
            }
            // repartir en el MISMO orden en que se concatenaron
            int off = 0;
            for (Encargo e : grupo) {
                List<int[]> mio = new ArrayList<>(e.venas.size());
                for (int i = 0; i < e.venas.size(); i++) {
                    mio.add(res.get(off++));
                }
                e.resultado = mio;
                e.listo.countDown();
                fusionadas.addAndGet(e.venas.size());
            }
        }
    }

    /** [DELTA] Suelta a todos los workers de una tanda con el mismo desenlace. (x_x) */
    private static void entregar(List<Encargo> tanda, List<int[]> nada, Throwable error) {
        for (Encargo e : tanda) {
            e.resultado = nada;
            e.error = error;
            e.listo.countDown();
        }
    }

    /**
     * [DELTA] (2026-11-13) El instrumento: `fusion` es cuantas venas van por sumision. Si no sube de
     * 5-12, el despachador no esta fusionando nada y el cerrojo se paga igual. (o_-)
     */
    public static String resumenDespacho() {
        if (!DESPACHO) {
            return "despacho=off";
        }
        long sum = sumisiones.get();
        long ven = fusionadas.get();
        return String.format(java.util.Locale.ROOT,
                "despacho=on sumisiones=%d venas=%d fusion=%.1f encargos=%d caido=%s",
                sum, ven, sum == 0L ? 0.0 : (double) ven / sum, encargos.get(),
                despachadorCaido);
    }


    // ------------------------------------------------------------------ taller por hilo

    /**
     * Espacio de trabajo POR HILO: buffers, kernel y buffers de host. Cada worker de worldgen escribe
     * y lee los suyos, asi que no hay nada que compartir (mismo criterio que `ArbolesGpu`). (o_-)
     */
    private static final class Taller {
        long paraDevice = -1;
        long kernel;
        long bufP;
        long bufSalida;
        long bufMetas;
        long bufSin;
        int capN;
        int capSalidaInts;
        ByteBuffer hostP;
        ByteBuffer hostSalida;
        ByteBuffer hostMetas;
        PointerBuffer gws;
        PointerBuffer lws;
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
        // [DELTA] + 2n: cuenta y bandera por vena, detras de las celdas. (o_-)
        Taller t = taller(dev, prog, n, totalInts + n * 2);
        if (t == null) {
            return null;
        }
        long cola = dev.colaMenas();

        // [DELTA] Un bloque: n*8 ints | n*6 doubles | n*2 longs. Los offsets los necesita el kernel
        // para verse a si mismo como tres arrays alineados. (o_-)
        int offD = n * PASO_I * 4;
        int offL = offD + n * PASO_D * 8;
        int bytesP = offL + n * PASO_L * 8;
        ByteBuffer hp = t.hostP;
        hp.clear();
        IntBuffer vi = hp.asIntBuffer();
        DoubleBuffer vd = hp.asDoubleBuffer();
        vd.position(n * PASO_I / 2);
        LongBuffer vl = hp.asLongBuffer();
        vl.position(offL / 8);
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
        hp.limit(bytesP);
        hp.position(0);

        ByteBuffer hm = t.hostMetas;
        hm.clear();
        hm.limit(32);
        IntBuffer mv = hm.asIntBuffer();
        for (int q = 0; q < 8; q++) {
            mv.put(q, 0);
        }

        long t0 = System.nanoTime();
        try {
            if (clEnqueueWriteBuffer(cola, t.bufP, false, 0L, hp,
                    (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                fallar("write params", -1);
                return null;
            }
            if (clEnqueueWriteBuffer(cola, t.bufMetas, false, 0L, hm,
                    (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                fallar("write metas", -1);
                return null;
            }

            clSetKernelArg1p(t.kernel, 0, t.bufP);
            clSetKernelArg1i(t.kernel, 1, offD);
            clSetKernelArg1i(t.kernel, 2, offL);
            clSetKernelArg1p(t.kernel, 3, t.bufSalida);
            clSetKernelArg1i(t.kernel, 4, n);
            clSetKernelArg1i(t.kernel, 5, totalInts);
            clSetKernelArg1i(t.kernel, 6, mundoMinY);
            clSetKernelArg1i(t.kernel, 7, mundoMaxY);
            clSetKernelArg1p(t.kernel, 8, t.bufSin);
            clSetKernelArg1p(t.kernel, 9, t.bufMetas);

            // [DELTA] UN WORK-GROUP POR VENA y 64 lanes por grupo (uno por esfera): `n * LANES`
            // work-items. Con el local fijo el driver no puede elegir un tamano que meta la vena
            // entera en un solo lane, que es lo que pasaba antes. (^o^)
            t.gws.put(0, (long) n * LANES);
            t.lws.put(0, LANES);
            int e = clEnqueueNDRangeKernel(cola, t.kernel, 1, (PointerBuffer) null, t.gws,
                    t.lws, (PointerBuffer) null, (PointerBuffer) null);
            if (e != CL_SUCCESS) {
                fallar("NDRange", e);
                return null;
            }
            long tEncolado = System.nanoTime();
            escrituraNs.addAndGet(tEncolado - t0);

            // [DELTA] (2026-11-13) UNA SOLA LECTURA. Antes eran TRES bloqueantes (`cuentas`,
            // `salida`, `metas`) y en WDDM cada una fuerza un flush + espera de ~100 us: eso era
            // el coste FIJO de 0,28 ms por despacho con el device ocioso, que multiplicado por
            // 15 despachos/chunk se come todo el ahorro. Las cuentas viajan DETRAS de las celdas
            // en el mismo buffer, asi que se traen en la misma llamada. (x_x)
            ByteBuffer hs = t.hostSalida;
            hs.clear();
            hs.limit((totalInts + n * 2) * 4);
            if (clEnqueueReadBuffer(cola, t.bufSalida, true, 0L, hs,
                    (PointerBuffer) null, (PointerBuffer) null) != CL_SUCCESS) {
                fallar("read salida", -1);
                return null;
            }
            long tLeido = System.nanoTime();
            lecturaNs.addAndGet(tLeido - tEncolado);

            // [DELTA] (2026-11-13) SONDA DE LA TRANSFERENCIA: con el device ya OCIOSO, la misma
            // lectura mide SOLO la copia (el kernel ya termino). Si esto es una fraccion grande de
            // `lectura`, el problema son los BYTES; si es pequena, es la espera del kernel y no
            // hay nada que rascar aqui. La encienden los tests. (x_x)
            if (SONDA_TRANSFER) {
                long ancho = (long) (totalInts + n * 2) * 4L;
                hs.clear();
                hs.limit((int) ancho);
                long s0 = System.nanoTime();
                if (clEnqueueReadBuffer(cola, t.bufSalida, true, 0L, hs,
                        (PointerBuffer) null, (PointerBuffer) null) == CL_SUCCESS) {
                    transferNs.addAndGet(System.nanoTime() - s0);
                }
                hs.clear();
                hs.limit((int) ancho);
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
                int c = vs.get(totalInts + v * 2);
                boolean desborde = vs.get(totalInts + v * 2 + 1) != 0;
                if (c < 0 || desborde) {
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
            venasLote.addAndGet(n);
            leerBytes.addAndGet(totalInts * 4L);
            hostNs.addAndGet(System.nanoTime() - tLeido);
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
            t.lws = memCallocPointer(1);
        }
        long ctx = dev.context();

        int necesitoN = n;
        if (necesitoN > t.capN) {
            int nueva = Math.max(necesitoN, t.capN * 2);
            liberarEscalares(t);
            t.err.clear();
            reAsignaciones.incrementAndGet();
            // [DELTA] UN buffer con los tres tramos (ints | doubles | longs): una escritura por
            // despacho en vez de tres. (o_-)
            t.bufP = clCreateBuffer(ctx, (long) CL_MEM_READ_ONLY, (long) nueva * PASO_P, t.err);
            if (t.bufP == 0) {
                fallar("createBuffer params", t.err.get(0));
                liberarEscalares(t);
                return null;
            }
            t.capN = nueva;
            t.hostP = BufferUtils.createByteBuffer(nueva * PASO_P);
        }

        if (necesitoInts > t.capSalidaInts) {
            int nueva = Math.max(necesitoInts, t.capSalidaInts * 2);
            if (t.bufSalida != 0) {
                clReleaseMemObject(t.bufSalida);
                t.bufSalida = 0;
            }
            t.err.clear();
            reAsignaciones.incrementAndGet();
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
        if (t.bufP != 0) {
            clReleaseMemObject(t.bufP);
            t.bufP = 0;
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
