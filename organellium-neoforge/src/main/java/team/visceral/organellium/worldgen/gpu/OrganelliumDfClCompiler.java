// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.ToFloatFunction;
import net.minecraft.util.Mth;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * [DELTA] W-GPU G3b: compilador de arboles de DensityFunctions a OpenCL C.
 *
 * <p>G3b-0: nodos puros (Constant/YClampedGradient/Noise/RangeChoice/Ap2/Mapped/MulOrAdd).
 * G3b-1: Markers como passthrough standalone (los caches solo activan DENTRO del pase
 * de NoiseChunk; fuera delegan directo), SPLINES en FLOAT32 con orden exacto, e
 * INTERPOLATED en modo esquinas (evalua el wrapped en las 8 esquinas de la celda +
 * trilerp con deltas enteros â€” equivalente al cache de corners de NoiseInterpolator
 * porque el wrapped es puro).
 *
 * <p>REGLA DE PARIDAD: cada emision replica el orden de operaciones Java exacto,
 * incluyendo FP32 en splines (lerpf, linearExtend) y divisiones enteras->double
 * de los deltas del interpolador.
 */
public final class OrganelliumDfClCompiler {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    public static final int LEAF_STRIDE = 16;

    /**
     * [DELTA] (2026-11-03) ESPECIALIZACION DE LA HOJA ({@code organellium.gpu.leaf.bake}, ON).
     *
     * <p><b>EL DEFECTO QUE ARREGLA</b>: los puntos de llamada pasan el indice de hoja como
     * LITERAL ({@code leaf_eval(1, ...)}, {@code leaf_eval(2, ...)}) pero la funcion lee el tipo
     * del buffer: {@code int type = (int)leafParams[base + 0];} y despues
     * {@code if (type == 0) ... if (type == 2) ...}. O sea: un load a {@code __global} y DOS ramas
     * por evaluacion de ruido, con un valor que se conoce al COMPILAR. Medido en el fuente volcado
     * del arbol del tablero: 5 puntos de llamada, todos con el indice literal.
     *
     * <p>Con el indice cocido, cada hoja se emite como {@code leaf_<i>} con su tipo, su offset, su
     * numero de octavas y sus constantes de perlin como LITERALES. Eso (a) quita los ~10 loads por
     * evaluacion, (b) pliega las dos ramas, y (c) le da al optimizador el numero de octavas como
     * constante, que es lo que le permite DESENROLLAR el bucle de {@code perlin_core}. No cambia
     * ningun valor: mismas funciones, mismos argumentos, mismo orden; solo constantes en vez de
     * datos (los literales son los MISMOS doubles que {@code finish()} escribe en leafParams).
     *
     * <p>Gate: {@code OverworldTreeBitExactTest}, {@code G3b1BitExactTest},
     * {@code BlendedNoiseBitExactTest}, {@code DfTreeBitExactTest} + {@code DfClCosteFijoTest}.
     * Kill-switch: {@code -Dorganellium.gpu.leaf.bake=0}. (^o^)
     */
    private static final boolean LEAF_BAKE = team.visceral.organellium.glue.config
            .OrganelliumFlags.getBoolean("organellium.gpu.leaf.bake", true);

    /** [DELTA] La hoja GENERICA (la de antes): lee el tipo del buffer y ramifica. (o_-) */
    private static final String LEAF_EVAL_GENERICO = """
            static double leaf_eval(int li, double lx, double ly, double lz,
                                    __global const uchar *allPerms,
                                    __global const double *allOxys,
                                    __global const double *allAmps,
                                    __global const double *leafParams) {
                int base = li * 16;
                int type = (int)leafParams[base + 0];
                if (type == 0) {
                    return perlin_core(allPerms + (long)(int)leafParams[base + 1] * 256,
                                       allOxys + (long)(int)leafParams[base + 1] * 3,
                                       allAmps + (int)leafParams[base + 1],
                                       (int)leafParams[base + 2],
                                       leafParams[base + 3], leafParams[base + 4], lx, ly, lz);
                }
                if (type == 2) {
                    return blended_eval(li, lx, ly, lz, allPerms, allOxys, allAmps, leafParams);
                }
                return normal_core(allPerms, allOxys, allAmps,
                                   (int)leafParams[base + 1], (int)leafParams[base + 2],
                                   leafParams[base + 3], leafParams[base + 4],
                                   leafParams[base + 5], lx, ly, lz);
            }
            """;

    /**
     * [DELTA] (2026-11-03) El bloque de {@code __LEAF_EVAL__}: la generica, o una funcion por hoja
     * con sus constantes cocidas (ver {@link #LEAF_BAKE}). (^o^)
     */
    private String leafEvalBlock(double[] lp) {
        if (!LEAF_BAKE || leafOrder.isEmpty()) {
            return LEAF_EVAL_GENERICO;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < leafOrder.size(); i++) {
            int b = i * LEAF_STRIDE;
            int tipo = (int) lp[b + 0];
            sb.append("static double leaf_").append(i)
                    .append("(double lx, double ly, double lz,\n")
                    .append("        __global const uchar *allPerms,\n")
                    .append("        __global const double *allOxys,\n")
                    .append("        __global const double *allAmps,\n")
                    .append("        __global const double *leafParams) {\n");
            if (tipo == 2) {
                // [DELTA] blended_eval lee sus propios parametros del buffer: se le pasa el
                // indice cocido y el resto sigue igual. (o_-)
                sb.append("    return blended_eval(").append(i)
                        .append(", lx, ly, lz, allPerms, allOxys, allAmps, leafParams);\n");
            } else {
                int off = (int) lp[b + 1];
                int nl = (int) lp[b + 2];
                if (tipo == 0) {
                    sb.append("    return perlin_core(allPerms + (long)").append(off).append(" * 256,\n")
                            .append("                       allOxys + (long)").append(off).append(" * 3,\n")
                            .append("                       allAmps + ").append(off).append(",\n")
                            .append("                       ").append(nl).append(",\n")
                            .append("                       ").append(dlit(lp[b + 3])).append(", ")
                            .append(dlit(lp[b + 4])).append(", lx, ly, lz);\n");
                } else {
                    sb.append("    return normal_core(allPerms, allOxys, allAmps,\n")
                            .append("                       ").append(off).append(", ").append(nl).append(",\n")
                            .append("                       ").append(dlit(lp[b + 3])).append(", ")
                            .append(dlit(lp[b + 4])).append(", ")
                            .append(dlit(lp[b + 5])).append(", lx, ly, lz);\n");
                }
            }
            sb.append("}\n\n");
        }
        return sb.toString();
    }

    /** [DELTA] Un double como literal hex-float exacto (round-trip garantizado). (o_-) */
    private static String dlit(double v) {
        return team.visceral.cytoplasm.parity.HexLiteral.c99(v);
    }

    /**
     * [DELTA] (2026-11-03) Reescribe {@code leaf_eval(<i>, ...)} a {@code leaf_<i>(...)}.
     *
     * <p>Se hace por TEXTO y no en los 6 formatos de emision a proposito: los puntos de llamada
     * estan repartidos por todo el emisor y tocarlos uno a uno es la forma de olvidar uno (y el
     * sintoma seria un `undeclared identifier` en el build, o sea el mundo a CPU). El patron solo
     * casa con un indice LITERAL, que es el contrato que el emisor ya cumple. (x_x)
     */
    private String especializarHojas(String src) {
        if (!LEAF_BAKE || leafOrder.isEmpty()) {
            return src;
        }
        return src.replaceAll("leaf_eval\\((\\d+),", "leaf_$1(");
    }

    /**
     * [DELTA] (2026-10-22) LOS HELPERS DE "SPLINES COMO DATOS". Se inyectan SOLO si el arbol los
     * usa (`__SPLINE_HELPERS__`): con ellos siempre presentes, el `prepare` del arbol de 474 K
     * chars FALLABA (medido).
     *
     * <p>SIN RECURSION: el arbol se recorre en UN BUCLE sobre el POST-ORDEN (los hijos ya estan en
     * `vals[]`). Un kernel recursivo mata el contexto en esta GPU, y ademas la recursion
     * reevaluaba los subarboles compartidos.
     */
    private static final String SPLINE_HELPERS = """
            static float coord_eval(int cid, int ix, int iy, int iz,
                                    __global const uchar *allPerms,
                                    __global const double *allOxys,
                                    __global const double *allAmps,
                                    __global const double *leafParams);

            // [DELTA] (2026-10-22) VALOR DE UN NODO: la hoja lo tiene en la TABLA (b+4) y el
            // multipunto en `vals[slot]`. POR QUE: el scratch NO tiene que ser de 433 floats
            // (todos los nodos): los multipuntos son 43 => 172 BYTES por work-item en vez de
            // 1.732 (con 433 el driver lo manda a memoria GLOBAL y el kernel se vuelve 16x mas
            // lento: MEDIDO 47 s frente a 3 s del camino de codigo).
            static float spline_val(int base, int id, __global const double *leafParams,
                                    __private float *vals) {
                int b = base + id * 8;
                if ((int)leafParams[b + 0] == 0) { return (float)leafParams[b + 4]; }
                return vals[(int)leafParams[b + 4]];
            }

            static float spline_eval(int raiz, int base, int ix, int iy, int iz,
                                     __global const uchar *allPerms,
                                     __global const double *allOxys,
                                     __global const double *allAmps,
                                     __global const double *leafParams) {
                __private float vals[%SPLINE_VALS%];
                int nOrden = %SPLINE_NORDEN%;
                for (int t = 0; t < nOrden; t++) {
                    int id = (int)leafParams[%SPLINE_ORDEN% + t];
                    int b = base + id * 8;
                    int n = (int)leafParams[b + 0];
                    if (n == 0) { continue; }
                    int kids = (int)leafParams[b + 1];
                    int loc = (int)leafParams[b + 2];
                    int der = (int)leafParams[b + 3];
                    int slot = (int)leafParams[b + 4];
                    int cid = (int)leafParams[b + 5];
                    float x = coord_eval(cid, ix, iy, iz, allPerms, allOxys, allAmps, leafParams);
                    int lo = 0;
                    int hi = n;
                    while (lo < hi) {
                        int mid = (lo + hi) >> 1;
                        if (x < (float)leafParams[base + loc + mid]) { hi = mid; }
                        else { lo = mid + 1; }
                    }
                    int i = lo - 1;
                    if (i < 0) {
                        float v = spline_val(base, (int)leafParams[base + kids], leafParams, vals);
                        float d = (float)leafParams[base + der];
                        vals[slot] = d == 0.0f ? v : v + d * (x - (float)leafParams[base + loc]);
                    } else if (i == n - 1) {
                        float v = spline_val(base, (int)leafParams[base + kids + i], leafParams, vals);
                        float d = (float)leafParams[base + der + i];
                        vals[slot] = d == 0.0f ? v : v + d * (x - (float)leafParams[base + loc + i]);
                    } else {
                        float f1 = (float)leafParams[base + loc + i];
                        float f2 = (float)leafParams[base + loc + i + 1];
                        float f3 = (x - f1) / (f2 - f1);
                        float v0 = spline_val(base, (int)leafParams[base + kids + i], leafParams, vals);
                        float v1 = spline_val(base, (int)leafParams[base + kids + i + 1], leafParams, vals);
                        float d0 = (float)leafParams[base + der + i];
                        float d1 = (float)leafParams[base + der + i + 1];
                        float e0 = d0 * (f2 - f1) - (v1 - v0);
                        float e1 = -d1 * (f2 - f1) + (v1 - v0);
                        float ler = v0 + f3 * (v1 - v0);
                        float corr = e0 + f3 * (e1 - e0);
                        vals[slot] = ler + f3 * (1.0f - f3) * corr;
                    }
                }
                return spline_val(base, raiz, leafParams, vals);
            }
            """;

    /** Parametros de celda para modo interpolador (G3b-1). null = sin modo. */
    public record CellParams(int firstX, int firstY, int firstZ, int cellWidth, int cellHeight) {
    }

    public static final class Compiled {
        public final String kernelSource;
        public final List<NormalNoise> leafOrder;
        public final byte[] perms;
        public final double[] oxys;
        public final double[] amps;
        public final double[] leafParams;
        /** Caches de columna (FlatCache/Cache2D): 0 = arbol sin pasada col_fill. */
        public final int columnSlots;
        /** Referencias vivas de los inners de cada slot (diagnostico in-game). */
        public final java.util.List<DensityFunction> colInnerDfs;
        public final java.util.List<Boolean> colFlatFlags;
        /**
         * [DELTA] (2026-10-21) MODO SLOTS (la medula del coral): las hojas
         * {@code Interpolated} NO se evaluan en el punto, se leen del LATTICE (las esquinas
         * ya calculadas por la GPU) => el bloque sale de 8 lecturas, no de 8 evaluaciones de
         * ruido (que es lo que hacia el camino GPU 10x mas lento que la CPU).
         *
         * <p>El orden de esta lista es el ORDEN DE LOS SLOTS: el que llena el lattice tiene
         * que rellenar los fillers en EXACTAMENTE este orden (slot i = lattice i).
         */
        public final java.util.List<DensityFunction> fillerOrder;
        /** [DELTA] (2026-10-21) La precision de ESTA compilacion (el coral: fp32 por regla). */
        public final boolean fp32;
        /**
         * [DELTA] (2026-10-22) Slots de MEMOIZACION por punto (0 = sin memoizacion). El kernel
         * reserva {@code memoSlots} valores por punto en un buffer que el HOST tiene que crear.
         */
        public final int memoSlots;

        Compiled(String src, List<NormalNoise> leaves, byte[] perms, double[] oxys,
                 double[] amps, double[] leafParams, int columnSlots,
                 java.util.List<DensityFunction> colInnerDfs, java.util.List<Boolean> colFlatFlags,
                 java.util.List<DensityFunction> fillers, boolean fp32) {
            this(src, leaves, perms, oxys, amps, leafParams, columnSlots, colInnerDfs,
                    colFlatFlags, fillers, fp32, 0);
        }

        Compiled(String src, List<NormalNoise> leaves, byte[] perms, double[] oxys,
                 double[] amps, double[] leafParams, int columnSlots,
                 java.util.List<DensityFunction> colInnerDfs, java.util.List<Boolean> colFlatFlags,
                 java.util.List<DensityFunction> fillers, boolean fp32, int memoSlots) {
            this.kernelSource = src;
            this.leafOrder = leaves;
            this.perms = perms;
            this.oxys = oxys;
            this.amps = amps;
            this.leafParams = leafParams;
            this.columnSlots = columnSlots;
            this.colInnerDfs = colInnerDfs;
            this.colFlatFlags = colFlatFlags;
            this.fillerOrder = fillers;
            this.fp32 = fp32;
            this.memoSlots = memoSlots;
        }
    }

    private static Field fNNFirst;
    private static Field fNNSecond;
    private static Field fNNValueFactor;
    private static Field fPNLevels;
    private static Field fPAmplitudes;
    private static Field fPLowIn;
    private static Field fPLowVal;
    private static Field fImpPerm;
    private static Field fImpXo;
    private static Field fImpYo;
    private static Field fImpZo;
    private static Field fBNMain;
    private static Field fBNMin;
    private static Field fBNMax;
    private static Field fBNXzMult;
    private static Field fBNYMult;
    private static Field fBNXzFac;
    private static Field fBNYFac;
    private static Field fBNSmear;
    private static boolean fieldsInit;

    // EmisiÃ³n actual (funciones separadas vs kernel body).
    private final StringBuilder functions = new StringBuilder();
    private final List<NormalNoise> leafOrder = new ArrayList<>();
    private final List<byte[]> permBlobs = new ArrayList<>();
    private final List<double[]> oxyBlobs = new ArrayList<>();
    private final List<double[]> ampBlobs = new ArrayList<>();
    private final Map<DensityFunction, String> funcCache = new IdentityHashMap<>();
    private final Map<CubicSpline<?, ?>, String> splineCache = new IdentityHashMap<>();

    // [DELTA] (2026-10-22) SPLINES COMO DATOS. Los tramos van a un BUFFER (dentro de leafParams,
    // que ya viaja a todas las funciones => sin tocar ninguna firma) y el arbol se recorre con
    // POST-ORDEN en un BUCLE PLANO. Dos razones, las dos medidas:
    //  (1) emitido como codigo son 1.965 ramas y 468 K chars (1,35 s por region; la misma hoja
    //      cuesta 55x mas que en el arbol pequeno);
    //  (2) con RECURSION en el kernel el driver se lleva el contexto (`finish err=-36`).
    private final List<SplineNode> splineNodes = new ArrayList<>();
    private final Map<CubicSpline<?, ?>, Integer> splineIds = new IdentityHashMap<>();
    /**
     * [DELTA] Ids de las coordenadas, POR FUNCION (no por instancia de `Coordinate`).
     *
     * <p>MEDIDO (2026-10-22): el overworld tiene **118 `Coordinate`** instancias pero solo **4
     * funciones** distintas (fn34 x63, fn39 x41, fn47 x11, fn49 x3) => el `if`-chain de
     * `coord_eval` eran 16.170 chars (43% del programa en datos) y CADA nodo de spline pagaba
     * hasta 118 comparaciones. Con la clave por funcion: 4 entradas.
     */
    private final Map<DensityFunction, Integer> coordIds = new IdentityHashMap<>();
    private final List<String> coordExprs = new ArrayList<>();
    private int splineBase;
    private int splineOrden;
    private int splineNOrden;
    private int splineNodos;
    /** [DELTA] Slots del scratch denso = numero de nodos MULTIPUNTO (no todos los nodos). */
    private int splineVals;
    /** [DELTA] Hay al menos UNA llamada al camino de datos (solo entonces se inyectan). */
    private boolean splineUsado;
    /** [DELTA] Guarda de reentrada: una coordenada que contiene splines se emite como codigo. */
    private boolean registrando;

    // [DELTA] (2026-10-22) MEMOIZACION POR PUNTO (E1-E4 del estudio `esqueleto-coste-2026-10-22`).
    // POR QUE: el programa emitido NO evalua el arbol, evalua TODOS SUS CAMINOS: 27 sitios de
    // `leaf_eval` en el fuente y 73.834 evaluaciones de ruido POR PUNTO (2.734x). Vanilla no hace
    // eso (`NoiseChunk.forChunk` mete `cacheAllInCell` en cada nodo compartido). Aqui se hace lo
    // mismo pero midiendo la multiplicidad REAL del codigo emitido.
    private static final boolean MEMO =
            !"false".equalsIgnoreCase(System.getProperty("organellium.gpu.memo", "true"));

    /**
     * [DELTA] (2026-10-26) TRAZA DE DESARROLLO del emisor (`-Dorganellium.dfcl.trace=true`).
     *
     * <p>POR QUE: cada nodo del arbol emitia DOS lineas de log (`emit` y `fnN &lt;=`) y ademas
     * pagaba `getClass().getSimpleName()` + `identityHashCode` en los ARGUMENTOS (se evaluan
     * antes de la llamada, aunque el nivel este filtrado). MEDIDO en el arbol overworld real:
     * <b>1.209 lineas por compilacion</b> (609 `emit` + 546 `fnN`) y la precarga (A3) tarda
     * <b>281 ms</b>, de los cuales solo <b>57 ms</b> son el build del driver =&gt; el resto es
     * Java, y la mayor parte es este log sincrono.
     *
     * <p>Es traza de DESARROLLO, no diagnostico: el diagnostico son las lineas de `finish`
     * (`arbol compilado`, `MEMO`, `splines`), que se quedan siempre. Apagada por defecto. (⌒‿⌒)
     */
    private static final boolean TRACE =
            Boolean.parseBoolean(System.getProperty("organellium.dfcl.trace", "false"));
    /** Aristas del grafo de llamadas: funcion -> (hijo -> sitios de llamada). */
    private final Map<String, Map<String, Integer>> aristas = new HashMap<>();
    /** Sentencias propias de cada funcion (proxy del coste). */
    private final Map<String, Integer> costePropio = new HashMap<>();
    /** Funcion que se esta emitiendo (para atribuir las aristas). */
    private String fnActual;
    /** La funcion de la raiz (la primera llamada de nivel superior). */
    private String fnRaiz;
    /** Nodos memoizados: funcion -> indice del slot. */
    private final Map<String, Integer> memoSubs = new HashMap<>();
    /**
     * [DELTA] Funciones que NO se pueden memoizar: reciben llamadas en coordenadas que NO son el
     * punto (las 8 ESQUINAS del nodo `Interpolated` y el `FlatCache` CUANTIZADO). Memoizarlas
     * devolveria el valor de otra posicion.
     */
    private final java.util.Set<String> noMemo = new java.util.HashSet<>();

    /**
     * [DELTA] (2026-10-22) SPLINES COMO DATOS: <b>default `code`</b> (`-Dorganellium.gpu.splines=data`
     * lo enciende).
     *
     * <p><b>MEDIDO EL 2026-10-22 (mismo arbol, `EsqueletoGateTest`, 14.161 puntos)</b>:
     * <pre>
     *   codigo : ~455 K chars -> primer lattice 2.975 ms
     *   datos  :   64.859     -> primer lattice 47.064 ms  (15,8x PEOR)
     * </pre>
     * => <b>el tamano NO es el coste</b> (bajar 35% los chars movio el build un 6%). El coste del
     * camino de datos es la MEMORIA: la tabla de nodos vive en {@code leafParams} (global, lectura
     * dispersa por nodo y por punto) y {@code float vals[]} es privada por work-item (spill). La
     * correccion NO es el tamano: la tabla es UNIFORME para todos los work-items => va a
     * {@code __constant} (broadcast) y {@code vals[]} especializado por raiz. Hasta medir eso, el
     * default es el camino de CODIGO.
     */
    public static final boolean SPLINES_DATOS =
            "data".equalsIgnoreCase(System.getProperty("organellium.gpu.splines", "code"));
    private int levelOffset = 0;
    private int varIdx = 0;
    private int funcIdx = 0;
    private CellParams cellParams; // null = interpolated no permitido
    /** [DELTA] (2026-10-21) La precision de ESTA compilacion (el coral: fp32 por regla). */
    private boolean fp32 = false;

    // [DELTA] (2026-10-21) MODO SLOTS (la medula del coral).
    //
    // Que es: en vez de evaluar la hoja interpolada EN EL PUNTO (8 evaluaciones del ruido
    // por bloque => el camino GPU era 10x mas lento que la CPU), se LEE del lattice: las
    // esquinas ya las calculo la GPU (una llamada de kernel por region) y aqui solo hay que
    // interpolarlas (8 lecturas por bloque). El algebra de la interpolacion es EXACTAMENTE
    // el de vanilla (`Mth.lerp3`), verificado bit a bit por `Lerp3BitExactTest`.
    //
    // Como se ordena: el indice de slot es el ORDEN DE RECORRIDO del arbol (el primero que
    // se encuentra es el slot 0) => `fillerOrder` lo expone para que el que llena el
    // lattice rellene los fillers en ese MISMO orden.
    private SlotParams slotParams; // null = modo normal
    private final List<DensityFunction> fillerOrder = new ArrayList<>();

    /**
     * [DELTA] (2026-10-21) Modo FUNCION DE DISPOSITIVO (el riÃ±on): el programa que se emite no
     * lleva kernel, lleva UNA funcion con este nombre (para inlinarla en otro kernel).
     */
    private String deviceName; // null = modo kernel
    /** [DELTA] (2026-10-23) Modo EXPRESION: emite el arbol como #define SUP_EXPR ... (sin funcion). */
    private boolean soloExpresion;

    /**
     * [DELTA] (2026-10-21) Geometria del lattice para el modo slots.
     *
     * <p>El lattice de una region cubre exactamente la celda: celdas de 4 bloques en X/Z y
     * 8 en Y, con el borde que necesita la interpolacion (+1 celda por eje).
     * El indice del lattice es {@code i + nx*k + nx*nz*j} (i=X, k=Z, j=Y), el MISMO que usa
     * `OrganelliumGpuRegionProducer.Lattice`.
     */
    public record SlotParams(int firstX, int firstY, int firstZ,
                             int cellWidth, int cellHeight,
                             int nx, int ny, int nz, int latSize,
                             int blocksX, int blocksY, int blocksZ) {
    }

    // ---- Caches de columna (FlatCache/Cache2D in-game): dos pasadas ----
    // Pasa 1 (col_fill): evalua el subarbol de cada slot UNA vez por columna
    // (25 por chunk) -> colScratch[slot*25+col]. Pasa 2 (df_eval): lee scratch.
    // AHORRO REAL: vanilla reutiliza estos valores entre las ~49 esquinas Y;
    // sin esto re-evaluamos los ruidos 2D caros 49x (por eso perdiamos vs CPU).
    private final java.util.List<String> colSlotInnerFns = new java.util.ArrayList<>();
    private final java.util.List<Boolean> colSlotIsFlat = new java.util.ArrayList<>();
    private final java.util.Map<String, Integer> colSlotByInnerFn = new java.util.HashMap<>();

    // ---- W-GPU v2 (WG-A/B): modo FP32 terreno-propio ----
    /** FP32: -Dorganellium.gpu.fp32=true. Suelta paridad 1:1 (producto documentado). */
    public static final boolean FP32 =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.fp32", "false"));

    private OrganelliumDfClCompiler(CellParams cp) {
        this.cellParams = cp;
    }

    /** [DELTA] (2026-10-21) Constructor del modo SLOTS (la medula del coral). */
    private OrganelliumDfClCompiler(SlotParams sp) {
        this.slotParams = sp;
    }

    /** Compila sin modo interpolador (markers = passthrough standalone). */
    public static Compiled compile(DensityFunction root) {
        return compile(root, null);
    }

    public static synchronized Compiled compile(DensityFunction root, CellParams cp) {
        return compile(root, cp, FP32);
    }

    /**
     * [DELTA] (2026-10-21) La precision como PARAMETRO (no solo el flag global).
     *
     * <p>REGLA DEL GENERAL: todo lo que es el coral (el fill entero) es <b>GPU f32</b>. El camino
     * viejo (el del cache de esquinas) conserva su flag global; el coral pide fp32 explicito
     * (asi los dos caminos pueden convivir sin que la precision se mezcle por accidente: mezclar
     * precisiones en la misma magnitud es la forma mas sutil de romper la coherencia del campo).
     */
    public static synchronized Compiled compile(DensityFunction root, CellParams cp, boolean fp32) {
        // [DELTA] (2026-10-26) EL COSTE PARTIDO (emit vs finish). Sin esto, "el arbol tarda 272 ms"
        // no dice DONDE: el emisor recursivo y el ensamblado (replace x9 + fp32 + firmas) son dos
        // sitios distintos y se optimizan distinto. Dos nanoTime, diagnostico permanente. (•_•)
        long t0 = System.nanoTime();
        OrganelliumDfClCompiler c = new OrganelliumDfClCompiler(cp);
        c.fp32 = fp32;
        c.initFields();
        long t1 = System.nanoTime();
        String result = c.emitCall(root, "ix", "iy", "iz");
        long t2 = System.nanoTime();
        Compiled out = c.finish(result);
        long t3 = System.nanoTime();
        LOGGER.info("[dfcl] coste: emit={} ms finish={} ms total={} ms ({} chars)",
                (t2 - t1) / 1_000_000L, (t3 - t2) / 1_000_000L,
                (t3 - t0) / 1_000_000L, out.kernelSource.length());
        return out;
    }

    /**
     * [DELTA] (2026-10-21) Compila el arbol en MODO SLOTS (la medula del coral): las hojas
     * {@code Interpolated} se leen del lattice (no se evaluan en el punto) y el programa
     * generado lleva el kernel {@code upsample} (que ademas interpola por bloque).
     *
     * <p>REGLA: el coral es fp32 => el modo slots sale SIEMPRE en float (el flag global no
     * aplica aqui: el coral no es el camino viejo).
     */
    public static synchronized Compiled compileSlots(DensityFunction root, SlotParams sp) {
        OrganelliumDfClCompiler c = new OrganelliumDfClCompiler(sp);
        c.fp32 = true;
        c.initFields();
        String result = c.emitCall(root, "ix", "iy", "iz");
        return c.finish(result);
    }

    /**
     * [DELTA] (2026-10-21) LA FUNCION DE DISPOSITIVO: un arbol compilado como UNA FUNCION
     * (no como kernel) para INLINARLO en otro kernel.
     *
     * <p>PARA QUE: el riÃ±on necesita el {@code barrierNoise} POR BLOQUE dentro de su propio
     * kernel (ese ruido decide el borde entre dos acuiferos: la "presion"). Sin esto habria
     * que evaluarlo en un pase aparte y pasar 6 MB de buffer por celda =&gt; con esto el kernel
     * lo calcula en el punto donde hace falta, sin buffer ni pase extra.
     *
     * <p>El fuente devuelto lleva el preludio (los helpers: {@code leaf_eval}, {@code mth_lerp},
     * ...) + las funciones del arbol + {@code static double <nombre>(int ix,int iy,int iz, ...)}
     * =&gt; se concatena DELANTE del kernel que lo llame. La firma de los buffers es la MISMA que
     * la del camino normal (perms/oxys/amps/leafParams/colScratch + el grid de columnas).
     */
    public static synchronized Compiled compileDeviceFunction(DensityFunction root, String nombre,
                                                              boolean fp32) {
        OrganelliumDfClCompiler c = new OrganelliumDfClCompiler((CellParams) null);
        c.fp32 = fp32;
        c.deviceName = nombre;
        c.initFields();
        String result = c.emitCall(root, "ix", "iy", "iz");
        return c.finish(result);
    }

    /**
     * [DELTA] (2026-10-23) EL ARBOL COMO EXPRESION (para INLINEARLO dentro de un bucle).
     *
     * <p><b>POR QUE</b> (medido): llamar al arbol como funcion de dispositivo desde un bucle hace
     * que el driver RECHACE el kernel al lanzarlo ({@code -5} con 4 work-items en 200 ms: no es
     * tiempo). Pero {@code evalTree} compila el MISMO arbol como KERNEL y funciona =&gt; lo que no
     * digiere es la funcion llamada N veces. Aqui el arbol se emite UNA vez
     * ({@code #define SUP_EXPR ...}) y el kernel lo usa dentro de su bucle: el grafo de llamadas
     * queda como el de {@code df_eval}, que si corre.
     *
     * <p>Los nombres deben ser los de las variables del kernel llamante (p.ej. {@code qx}, {@code y},
     * {@code qz}).
     */
    public static synchronized Compiled compileExpression(DensityFunction root,
                                                          String ix, String iy, String iz,
                                                          boolean fp32) {
        OrganelliumDfClCompiler c = new OrganelliumDfClCompiler((CellParams) null);
        c.fp32 = fp32;
        c.soloExpresion = true;
        c.initFields();
        String result = c.emitCall(root, ix, iy, iz);
        return c.finish(result);
    }

    private void initFields() {
        if (fieldsInit) return;
        try {
            fNNFirst = NormalNoise.class.getDeclaredField("first");
            fNNSecond = NormalNoise.class.getDeclaredField("second");
            fNNValueFactor = NormalNoise.class.getDeclaredField("valueFactor");
            for (Field f : new Field[]{fNNFirst, fNNSecond, fNNValueFactor}) f.setAccessible(true);

            Class<?> pc = PerlinNoise.class;
            fPNLevels = pc.getDeclaredField("noiseLevels");
            fPAmplitudes = pc.getDeclaredField("amplitudes");
            fPLowIn = pc.getDeclaredField("lowestFreqInputFactor");
            fPLowVal = pc.getDeclaredField("lowestFreqValueFactor");
            for (Field f : new Field[]{fPNLevels, fPAmplitudes, fPLowIn, fPLowVal}) f.setAccessible(true);

            Class<?> ic = net.minecraft.world.level.levelgen.synth.ImprovedNoise.class;
            fImpPerm = ic.getDeclaredField("p");
            fImpXo = ic.getDeclaredField("xo");
            fImpYo = ic.getDeclaredField("yo");
            fImpZo = ic.getDeclaredField("zo");
            for (Field f : new Field[]{fImpPerm, fImpXo, fImpYo, fImpZo}) f.setAccessible(true);
            Class<?> bc = net.minecraft.world.level.levelgen.synth.BlendedNoise.class;
            fBNMain = bc.getDeclaredField("mainNoise");
            fBNMin = bc.getDeclaredField("minLimitNoise");
            fBNMax = bc.getDeclaredField("maxLimitNoise");
            fBNXzMult = bc.getDeclaredField("xzMultiplier");
            fBNYMult = bc.getDeclaredField("yMultiplier");
            fBNXzFac = bc.getDeclaredField("xzFactor");
            fBNYFac = bc.getDeclaredField("yFactor");
            fBNSmear = bc.getDeclaredField("smearScaleMultiplier");
            for (Field f : new Field[]{fBNMain, fBNMin, fBNMax, fBNXzMult, fBNYMult,
                    fBNXzFac, fBNYFac, fBNSmear}) f.setAccessible(true);
            fieldsInit = true;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    /**
     * Garantiza que df sea evaluble como llamada a funcion estatica y retorna
     * la expresion de llamada con los punteros de buffers.
     */
    private String emitCall(DensityFunction df, String px, String py, String pz) {
        // Constantes: inline directo (sin funcion).
        if (df instanceof DensityFunctions.Constant c) {
            return lit(c.value());
        }
        String fname = ensureFunction(df);
        // [DELTA] (2026-10-21) modo SLOTS: las funciones reciben el puntero al lattice.
        if (slotParams != null) {
            return fname + "(" + px + "," + py + "," + pz
                    + ",lat,allPerms,allOxys,allAmps,leafParams)";
        }
        return llamada(fname, px, py, pz);
    }

    /**
     * [DELTA] (2026-10-22) E1: la llamada a una funcion, registrando la ARISTA (para la
     * multiplicidad por punto) y marcando las que no se pueden memoizar (coordenadas != punto).
     */
    private String llamada(String fname, String px, String py, String pz) {
        if (fnActual != null) {
            aristas.computeIfAbsent(fnActual, k -> new HashMap<>()).merge(fname, 1, Integer::sum);
        } else if (fnRaiz == null) {
            fnRaiz = fname;
        }
        boolean plano = (px.equals("cx") && py.equals("cy") && pz.equals("cz"))
                || (px.equals("ix") && py.equals("iy") && pz.equals("iz"));
        if (!plano) {
            noMemo.add(fname);
        }
        return fname + "(" + px + "," + py + "," + pz + ",allPerms,allOxys,allAmps,leafParams)";
    }

    /** Registra df como funcion standalone y retorna SOLO su nombre. */
    private String ensureFunction(DensityFunction df) {
        String cached = funcCache.get(df);
        if (cached != null) {
            return cached;
        }
        String fname = "fn" + (funcIdx++);
        funcCache.put(df, fname);
        if (TRACE) {
            LOGGER.info("[dfcl] fn{} <= {}", fname, df.getClass().getSimpleName());
        }

        StringBuilder fnBody = new StringBuilder();
        String previo = fnActual;
        fnActual = fname;   // [DELTA] E1: las llamadas dentro de este cuerpo son aristas SUYAS
        String expr;
        try {
            expr = emit(df, "cx", "cy", "cz", fnBody); // puede registrar sub-funciones recursivamente
        } finally {
            fnActual = previo;
        }
        int stmts = 1;
        for (int i = 0; i < fnBody.length(); i++) {
            if (fnBody.charAt(i) == ';') stmts++;
        }
        costePropio.put(fname, stmts);
        if (TRACE) {
            LOGGER.info("[dfcl] fn{} body={} chars, expr={}", fname, fnBody.length(), expr);
        }
        // [DELTA] (2026-10-21) modo SLOTS: la funcion recibe el puntero al lattice.
        // [DELTA] (2026-10-21) MEDIDO Y DESCARTADO: `__attribute__((noinline))` en las funciones
        // generadas. Se probo para matar los spills del arbol grande y salio 4x PEOR (6,6-9,2 s
        // por region frente a 1,1-2,3 s): el driver castiga la llamada con seis parametros (tres
        // de ellos buffers) mas de lo que ahorra en registros. => NO se pone. La palanca que
        // queda es el TRABAJO POR WORK-ITEM (varios puntos por hilo), no la presion de registros.
        String sig = slotParams != null
                ? "static double %s(int cx, int cy, int cz,"
                        + " __global const double* lat,"
                        + " __global const uchar* allPerms,"
                        + " __global const double* allOxys, __global const double* allAmps,"
                        + " __global const double* leafParams) {\n%s    return %s;\n}\n"
                : "static double %s(int cx, int cy, int cz,"
                        + " __global const uchar* allPerms,"
                        + " __global const double* allOxys, __global const double* allAmps,"
                        + " __global const double* leafParams) {\n%s    return %s;\n}\n";
        functions.append(String.format(sig, fname, fnBody, expr));
        return fname;
    }

    private String nextVar() {
        return "v" + (varIdx++);
    }

    /** Emite sentencias + expresion final para df en el contexto actual (px/py/pz). */
    private String emit(DensityFunction df, String ix, String iy, String iz, StringBuilder sb) {
        if (TRACE) {
            LOGGER.info("[dfcl] emit {} ({})", df.getClass().getSimpleName(),
                    Integer.toHexString(System.identityHashCode(df)));
        }
        if (df instanceof DensityFunctions.Constant c) {
            return lit(c.value());
        }
        // YClampedGradient
        if (df instanceof DensityFunctions.YClampedGradient g) {
            String t = nextVar();
            String v = nextVar();
            sb.append(String.format("    double %s = ((double)%s - %s) / (%s - %s);\n",
                    t, iy, lit((double) g.fromY()), lit((double) g.toY()), lit((double) g.fromY())));
            sb.append(String.format("    %s = %s < 0.0 ? 0.0 : (%s > 1.0 ? 1.0 : %s);\n", t, t, t, t));
            sb.append(String.format("    double %s = %s + %s * (%s - %s);\n",
                    v, lit(g.fromValue()), t, lit(g.toValue()), lit(g.fromValue())));
            return v;
        }
        // Noise
        if (df instanceof DensityFunctions.Noise n) {
            NormalNoise nn = n.noise().noise();
            if (nn == null) return "0.0";
            int li = registerLeaf(nn);
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = leaf_eval(%d, (double)%s * %s, (double)%s * %s, (double)%s * %s, allPerms, allOxys, allAmps, leafParams);\n",
                    v, li, ix, lit(n.xzScale()), iy, lit(n.yScale()), iz, lit(n.xzScale())));
            return v;
        }
        // RangeChoice
        if (df instanceof DensityFunctions.RangeChoice rc) {
            String in = emit(rc.input(), ix, iy, iz, sb);
            String a = emit(rc.whenInRange(), ix, iy, iz, sb);
            String b = emit(rc.whenOutOfRange(), ix, iy, iz, sb);
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = (%s >= %s && %s < %s) ? %s : %s;\n",
                    v, in, lit(rc.minInclusive()), in, lit(rc.maxExclusive()), a, b));
            return v;
        }
        // MulOrAdd (factories add/mul con argumento constante)
        if (df instanceof DensityFunctions.MulOrAdd moa) {
            String a = emit(moa.input(), ix, iy, iz, sb);
            String v = nextVar();
            if (moa.specificType() == DensityFunctions.MulOrAdd.Type.MUL) {
                sb.append(String.format("    double %s = %s * %s;\n", v, a, lit(moa.argument())));
            } else {
                sb.append(String.format("    double %s = %s + %s;\n", v, a, lit(moa.argument())));
            }
            return v;
        }
        // Ap2
        if (df instanceof DensityFunctions.TwoArgumentSimpleFunction
                && df instanceof DensityFunctions.Ap2 ap) {
            String a = emit(ap.argument1(), ix, iy, iz, sb);
            String b = emit(ap.argument2(), ix, iy, iz, sb);
            String v = nextVar();
            switch (ap.type()) {
                case ADD -> sb.append(String.format("    double %s = %s + %s;\n", v, a, b));
                case MUL -> sb.append(String.format("    double %s = %s == 0.0 ? 0.0 : %s * %s;\n", v, a, a, b));
                case MIN -> sb.append(String.format("    double %s = fmin(%s, %s);\n", v, a, b));
                case MAX -> sb.append(String.format("    double %s = fmax(%s, %s);\n", v, a, b));
            }
            return v;
        }
        // Mapped
        if (df instanceof DensityFunctions.Mapped m) {
            String a = emit(m.input(), ix, iy, iz, sb);
            String v = nextVar();
            switch (m.type()) {
                case ABS -> sb.append(String.format("    double %s = fabs(%s);\n", v, a));
                case SQUARE -> sb.append(String.format("    double %s = %s * %s;\n", v, a, a));
                case CUBE -> sb.append(String.format("    double %s = %s * %s * %s;\n", v, a, a, a));
                case HALF_NEGATIVE -> sb.append(String.format(
                        "    double %s = %s > 0.0 ? %s : %s * 0.5;\n", v, a, a, a));
                case QUARTER_NEGATIVE -> sb.append(String.format(
                        "    double %s = %s > 0.0 ? %s : %s * 0.25;\n", v, a, a, a));
                case SQUEEZE -> sb.append(String.format(
                        "    double sq_%s = clamp(%s, -1.0, 1.0); double %s = sq_%s / 2.0 - sq_%s * sq_%s * sq_%s / 24.0;\n",
                        v, a, v, v, v, v, v));
            }
            return v;
        }
        // Markers: FUERA del pase de NoiseChunk los caches delegan directo (vanilla:
        // Cache2D/CacheOnce/FlatCache/Interpolated hacen function.compute(ctx) si ctx != chunk).
        if (df instanceof DensityFunctions.Marker mk) {
            if (mk.type() == DensityFunctions.Marker.Type.Interpolated
                    && (cellParams != null || slotParams != null)) {
                return emitInterpolated(mk.wrapped(), ix, iy, iz, sb);
            }
            return emit(mk.wrapped(), ix, iy, iz, sb);
        }
        // HolderHolder: referencia de registro (continents/erosion/ridges/depth...) -> delegar
        if (df instanceof DensityFunctions.HolderHolder hh) {
            return emitCall(hh.function().value(), ix, iy, iz);
        }
        // BlendAlpha/BlendOffset standalone: constantes vanilla (1.0 / 0.0)
        if (df == DensityFunctions.BlendAlpha.INSTANCE) {
            return "1.0";
        }
        if (df == DensityFunctions.BlendOffset.INSTANCE) {
            return "0.0";
        }
        // BlendDensity standalone: IDENTIDAD. Vanilla delega a ctx.getBlender()
        // .blendDensity(ctx, input) â€” con Blender.EMPTY (contexto plano) es passthrough.
        // (El 'return 0.0' que se ve en DensityFunctions.java es de BlendOffset.)
        if (df instanceof DensityFunctions.BlendDensity bd) {
            return emit(bd.input(), ix, iy, iz, sb);
        }
        // Clamp: Mth.clamp(input, min, max)
        if (df instanceof DensityFunctions.Clamp cl) {
            String a = emit(cl.input(), ix, iy, iz, sb);
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = %s < %s ? %s : (%s > %s ? %s : %s);\n",
                    v, a, lit(cl.minValue()), lit(cl.minValue()),
                    a, lit(cl.maxValue()), lit(cl.maxValue()), a));
            return v;
        }
        // ShiftedNoise: noise.getValue(x*xz+shiftX, y*yScale+shiftY, z*xz+shiftZ)
        if (df instanceof DensityFunctions.ShiftedNoise sn) {
            NormalNoise nn = sn.noise().noise();
            if (nn == null) return "0.0";
            int li = registerLeaf(nn);
            String ex = emit(sn.shiftX(), ix, iy, iz, sb);
            String ey = emit(sn.shiftY(), ix, iy, iz, sb);
            String ez = emit(sn.shiftZ(), ix, iy, iz, sb);
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = leaf_eval(%d, (double)%s * %s + %s, (double)%s * %s + %s, (double)%s * %s + %s, allPerms, allOxys, allAmps, leafParams);\n",
                    v, li, ix, lit(sn.xzScale()), ex, iy, lit(sn.yScale()), ey, iz, lit(sn.xzScale()), ez));
            return v;
        }
        // WeirdScaledSampler: d0=mapper(input); d0*abs(noise(x/d0,y/d0,z/d0))
        if (df instanceof DensityFunctions.WeirdScaledSampler ws) {
            NormalNoise nn = ws.noise().noise();
            if (nn == null) return "0.0";
            int li = registerLeaf(nn);
            String vin = emit(ws.input(), ix, iy, iz, sb);
            String d0 = nextVar();
            if (ws.rarityValueMapper() == DensityFunctions.WeirdScaledSampler.RarityValueMapper.TYPE1) {
                sb.append(String.format(
                        "    double %s = %s < -0.5 ? 0.75 : (%s < 0.0 ? 1.0 : (%s < 0.5 ? 1.5 : 2.0));\n",
                        d0, vin, vin, vin));
            } else {
                sb.append(String.format(
                        "    double %s = %s < -0.75 ? 0.5 : (%s < -0.5 ? 0.75 : (%s < 0.5 ? 1.0 : (%s < 0.75 ? 2.0 : 3.0)));\n",
                        d0, vin, vin, vin, vin));
            }
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = %s * fabs(leaf_eval(%d, (double)%s / %s, (double)%s / %s, (double)%s / %s, allPerms, allOxys, allAmps, leafParams));\n",
                    v, d0, li, ix, d0, iy, d0, iz, d0));
            return v;
        }
        // ShiftA/ShiftB: offsetNoise.getValue(a*0.25,b*0.25,c*0.25)*4.0
        // ShiftA = (x,0,z); ShiftB = (z,x,0)
        if (df instanceof DensityFunctions.ShiftA sa) {
            NormalNoise nn = sa.offsetNoise().noise();
            if (nn == null) return "0.0";
            int li = registerLeaf(nn);
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = leaf_eval(%d, (double)%s * 0.25, 0.0, (double)%s * 0.25, allPerms, allOxys, allAmps, leafParams) * 4.0;\n",
                    v, li, ix, iz));
            return v;
        }
        if (df instanceof DensityFunctions.ShiftB sbn) {
            NormalNoise nn = sbn.offsetNoise().noise();
            if (nn == null) return "0.0";
            int li = registerLeaf(nn);
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = leaf_eval(%d, (double)%s * 0.25, (double)%s * 0.25, 0.0, allPerms, allOxys, allAmps, leafParams) * 4.0;\n",
                    v, li, iz, ix));
            return v;
        }
        // Shift generico: (x,y,z) directos
        if (df instanceof DensityFunctions.Shift sh) {
            NormalNoise nn = sh.offsetNoise().noise();
            if (nn == null) return "0.0";
            int li = registerLeaf(nn);
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = leaf_eval(%d, (double)%s * 0.25, (double)%s * 0.25, (double)%s * 0.25, allPerms, allOxys, allAmps, leafParams) * 4.0;\n",
                    v, li, ix, iy, iz));
            return v;
        }
        // BlendedNoise: old_blended_noise - tres stacks (main/min/max)
        if (df instanceof net.minecraft.world.level.levelgen.synth.BlendedNoise bn) {
            int li = registerBlended(bn);
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = blended_eval(%d, (double)%s, (double)%s, (double)%s, allPerms, allOxys, allAmps, leafParams);\n",
                    v, li, ix, iy, iz));
            return v;
        }
        // Spline
        if (df instanceof DensityFunctions.Spline s) {
            // [DELTA] (2026-10-22) Camino de DATOS: el arbol va en leafParams y se recorre con
            // POST-ORDEN en un bucle plano (emitido como codigo son 1.965 ramas y 468 K chars).
            int idDatos = splineData(s.spline());
            if (idDatos >= 0) {
                String v = nextVar();
                sb.append(String.format(
                        "    double %s = (double)spline_eval(%d, %%SPLINE_BASE%%, %s, %s, %s,"
                                + " allPerms, allOxys, allAmps, leafParams);\n",
                        v, idDatos, ix, iy, iz));
                return v;
            }
            String fname = splineFunc(s.spline());
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = (double)%s(%s, %s, %s, allPerms, allOxys, allAmps, leafParams);\n",
                    v, fname, ix, iy, iz));
            return v;
        }
        // Wrappers INTERNOS de NoiseChunk (aparecen solo in-game: mapAll(this::wrap)
        // reemplaza los markers del arbol por estas clases). Son memoizacion pura:
        // soltar el cache no cambia valores.
        //  - FlatCache: wrapped evaluado en (quart(X), Y=0, quart(Z)) â€” pin vanilla.
        //  - Cache2D / CacheOnce: wrapped directo (funciones ya independientes de Y).
        if (isNoiseChunkWrapper(df)) {
            DensityFunction inner = noiseChunkWrapped(df);
            String cls = df.getClass().getSimpleName();
            boolean colCacheOn = !FP32 && Boolean.parseBoolean(
                    System.getProperty("organellium.gpu.colcache", "true"));
            if ((cFlatCache.isInstance(df) || cCache2D.isInstance(df)) && colCacheOn) {
                // Slot de columna: inner se evalua UNA vez por columna en col_fill;
                // aqui solo leemos scratch. Slot id ASIGNADO POST-recursion para que
                // las dependencias (slots anidados) tengan indice menor y col_fill
                // las llene antes dentro del mismo work-item.
                String innerFn = ensureFunction(inner);
                boolean isFlat = cFlatCache.isInstance(df);
                int slot = colSlotByInnerFn.computeIfAbsent(innerFn,
                        k -> {
                            colSlotInnerFns.add(innerFn);
                            colSlotIsFlat.add(isFlat);
                            return colSlotInnerFns.size() - 1;
                        });
                String v = nextVar();
                sb.append(String.format(
                        "    double %s = col_read(colScratch, %d, cx, cz, gBaseX, gBaseZ, cellW);\n",
                        v, slot));
                return v;
            }
            // CacheOnce: memo por posicion exacta de funcion pura -> passthrough.
            // Tambien cae aqui FlatCache/Cache2D con colcache=false (aislamiento).
            String innerFn = ensureFunction(inner);
            if (cFlatCache.isInstance(df)) {
                String v = nextVar();
                // [DELTA] E1: se llama en coordenadas CUANTIZADAS (no el punto) => no memoizable,
                // pero la arista SI cuenta (es una ejecucion mas de esa funcion por punto).
                noMemo.add(innerFn);
                if (fnActual != null) {
                    aristas.computeIfAbsent(fnActual, k -> new HashMap<>())
                            .merge(innerFn, 1, Integer::sum);
                }
                sb.append(String.format(
                        "    double %s = %s(((int)%s >> 2) << 2, 0.0, ((int)%s >> 2) << 2, allPerms, allOxys, allAmps, leafParams);%n",
                        v, innerFn, ix, iz));
                return v;
            }
            return llamada(innerFn, ix, iy, iz);
        }
        throw new UnsupportedOperationException(
                "G3b: nodo no soportado: " + df.getClass().getName());
    }

    private static volatile boolean ncwInit;
    private static Class<?> cFlatCache, cCache2D, cCacheOnce;

    private static boolean isNoiseChunkWrapper(DensityFunction df) {
        if (!ncwInit) {
            try {
                String base = "net.minecraft.world.level.levelgen.NoiseChunk$";
                cFlatCache = Class.forName(base + "FlatCache");
                cCache2D = Class.forName(base + "Cache2D");
                cCacheOnce = Class.forName(base + "CacheOnce");
                ncwInit = true;
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }
        return cFlatCache.isInstance(df) || cCache2D.isInstance(df) || cCacheOnce.isInstance(df);
    }

    private static DensityFunction noiseChunkWrapped(DensityFunction df) {
        try {
            var m = df.getClass().getMethod("wrapped");
            // Module barrier: clase package-private => invoke exige setAccessible
            // aunque el metodo sea public (leccion accessors, regla 14).
            m.setAccessible(true);
            return (DensityFunction) m.invoke(df);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "wrapped() de wrapper NoiseChunk: " + df.getClass().getName(), e);
        }
    }

    /** Llamada estandar a una funcion ya registrada (helpers de emision). */
    private String ensureFunctionCall(String fnName, String ix, String iy, String iz) {
        return fnName + "(" + ix + "," + iy + "," + iz
                + ",allPerms,allOxys,allAmps,leafParams)";
    }

    /**
     * Interpolado en modo esquinas: evalua el wrapped en las 8 esquinas de la celda
     * y trilerpa con deltas enteros (replica exacta de NoiseChunk.NoiseInterpolator).
     */
    private String emitInterpolated(DensityFunction wrapped, String ix, String iy, String iz, StringBuilder sb) {
        // [DELTA] (2026-10-21) MODO SLOTS (la medula del coral): las 8 esquinas SE LEEN del
        // lattice (la GPU ya las calculo) en vez de evaluarse en el punto. El algebra de la
        // interpolacion es el MISMO que el de vanilla (bit a bit, ver Lerp3BitExactTest).
        if (slotParams != null) {
            return emitInterpolatedSlots(wrapped, ix, iy, iz, sb);
        }
        int cw = cellParams.cellWidth();
        int ch = cellParams.cellHeight();
        // Registrar el wrapped como funcion y obtener SOLO el nombre (los puntos de
        // llamada reales son las esquinas de la celda, no cx/cy/cz literales).
        String innerFn = ensureFunction(wrapped);
        // [DELTA] (2026-10-22) E1: OCHO llamadas en las ESQUINAS => no memoizable (memoizar
        // devolveria el valor del punto, no el de la esquina); las aristas si cuentan.
        noMemo.add(innerFn);
        if (fnActual != null) {
            aristas.computeIfAbsent(fnActual, k -> new HashMap<>()).merge(innerFn, 8, Integer::sum);
        }

        String v = nextVar();
        // SIN llaves: los vars deben quedar en scope del kernel (nombres Ãºnicos).
        // celda actual (division entera como vanilla: (block - start)/cellSize)
        sb.append(String.format("    int ccx = (%s - %d) / %d;\n", ix, cellParams.firstX(), cw));
        sb.append(String.format("    int ccy = (%s - %d) / %d;\n", iy, cellParams.firstY(), ch));
        sb.append(String.format("    int ccz = (%s - %d) / %d;\n", iz, cellParams.firstZ(), cw));
        sb.append(String.format("    int sx = %d + ccx * %d;\n", cellParams.firstX(), cw));
        sb.append(String.format("    int sy = %d + ccy * %d;\n", cellParams.firstY(), ch));
        sb.append(String.format("    int sz = %d + ccz * %d;\n", cellParams.firstZ(), cw));
        // deltas EXACTOS vanilla: (double)inCell / (double)cellSize
        sb.append(String.format("    double dx = (double)(%s - sx) / (double)%d;\n", ix, cw));
        sb.append(String.format("    double dy = (double)(%s - sy) / (double)%d;\n", iy, ch));
        sb.append(String.format("    double dz = (double)(%s - sz) / (double)%d;\n", iz, cw));
        // 8 esquinas via la funcion del wrapped
        String[] cn = new String[8];
        int[][] offs = {{0, 0, 0}, {cw, 0, 0}, {0, ch, 0}, {cw, ch, 0},
                {0, 0, cw}, {cw, 0, cw}, {0, ch, cw}, {cw, ch, cw}};
        for (int i = 0; i < 8; i++) {
            sb.append(String.format("    double c%d = %s(sx + %d, sy + %d, sz + %d, allPerms, allOxys, allAmps, leafParams);\n",
                    i, innerFn, offs[i][0], offs[i][1], offs[i][2]));
            cn[i] = "c" + i;
        }
        // Mth.lerp3(a,b,c, n000,n100,n010,n110, n001,n101,n011,n111)
        //  = lerp(c, lerp2(a,b,n000,n100,n010,n110), lerp2(a,b,n001,n101,n011,n111))
        // orden vanilla de NoiseInterpolator: noise000..111 = slice0/slice1 indices
        sb.append(String.format(
                "    double z%sa = mth_lerp(dy, mth_lerp(dx, %s, %s), mth_lerp(dx, %s, %s));\n",
                v, cn[0], cn[1], cn[2], cn[3]));
        sb.append(String.format(
                "    double z%sb = mth_lerp(dy, mth_lerp(dx, %s, %s), mth_lerp(dx, %s, %s));\n",
                v, cn[4], cn[5], cn[6], cn[7]));
        sb.append(String.format("    double %s = mth_lerp(dz, z%sa, z%sb);\n", v, v, v));
        return v;
    }

    /**
     * [DELTA] (2026-10-21) MODO SLOTS: la hoja interpolada se lee del LATTICE.
     *
     * <p>El lattice de una region tiene la geometria de vanilla: celdas de {@code cellWidth}
     * bloques en X/Z y {@code cellHeight} en Y, y el indice es
     * {@code i + nx*k + nx*nz*j} (i=X, k=Z, j=Y) â€” el MISMO que usa
     * {@code OrganelliumGpuRegionProducer.Lattice}.
     *
     * <p>El orden de las 8 esquinas es el de vanilla ({@code NoiseChunk$NoiseInterpolator}):
     * n000, n100, n010, n110, n001, n101, n011, n111 => (X, Y, Z) con X variando primero.
     * Y el algebra del lerp3 es el MISMO que el del "modo esquinas" de arriba (=> bit a bit).
     */
    private String emitInterpolatedSlots(DensityFunction wrapped, String ix, String iy, String iz,
                                         StringBuilder sb) {
        SlotParams sp = slotParams;
        int cw = sp.cellWidth();
        int ch = sp.cellHeight();
        int slot = fillerOrder.size();
        fillerOrder.add(wrapped);

        String v = nextVar();
        // [DELTA] (2026-10-21) TODOS los locales llevan el slot: dos hojas interpoladas en la
        // MISMA fonction redeclararian ccx/sx/dx (el error del compilador OpenCL: "redefinition
        // of 'ccx'"). El "modo esquinas" tiene ese mismo bug latente (c0..c7).
        String p = "s" + slot + "_";
        // [DELTA] (2026-10-26) EL ORIGEN DE LA CELDA ESTA HORNEADO, y es el bug del dia. Aqui se
        // emiten `sp.firstX()/firstY()/firstZ()` como LITERALES en el fuente del kernel, mientras
        // el kernel `upsample` RECIBE `firstX/firstY/firstZ` como argumentos (los pone
        // `upsampleEn` por celda). Y la sesion de la medula se cachea POR ARBOL (`compartida`), asi
        // que la PRIMERA celda compilada deja su origen grabado para TODAS las demas. Medido
        // volcando el fuente: el juego tenia `(cx - 0) / 4` y el test `(cx - -64) / 4` => para una
        // celda en (-64,64) el `ccx` salia NEGATIVO y leia nodos de reticula equivocados.
        // OJO: NO se puede sustituir por los argumentos `firstX/firstY/firstZ` sin mas: este codigo
        // NO aterriza en el cuerpo de `upsample`, sino en una funcion auxiliar que NO los recibe
        // (medido: `error: use of undeclared identifier 'firstX'`). El arreglo correcto es pasarlos
        // a esa funcion, o compilar la sesion POR GEOMETRIA. (o_O)
        // [DELTA] (2026-10-26) EL ORIGEN DE LA CELDA, SIN NECESITARLO: COORDENADA LOCAL.
        // EL BUG QUE ARREGLA (el de todo el dia): aqui se horneaban `sp.firstX()/firstZ()` como
        // LITERALES, mientras la sesion de la medula se cachea POR ARBOL => la PRIMERA celda
        // compilada dejaba su origen grabado para TODAS las demas. Medido volcando el fuente: el
        // juego tenia `(cx - 0) / 4` y el test `(cx - -64) / 4`; para una celda en (-64,64) el
        // `ccx` salia NEGATIVO y leia nodos de reticula equivocados (pilares de roca en el techo,
        // muros finos, y todo local => sobrevivia a cualquier biseccion de las etapas).
        // EL ARREGLO: `cx - firstX` es la posicion LOCAL en la celda, y las celdas son de `blocksX`
        // bloques ALINEADAS a `blocksX`. Se calcula con division entera hacia abajo (C trunca hacia
        // cero, de ahi el ajuste de los negativos) => no hace falta el origen, ni argumentos
        // nuevos, ni tocar la firma de ninguna funcion generada. (o_O)
        // `firstY` SI se queda como literal: es constante (-64) en todas las celdas.
        int bxCelda = sp.blocksX();
        int bzCelda = sp.blocksZ();
        String lx = "((" + ix + ") - " + bxCelda + " * ((" + ix + ") >= 0 ? (" + ix + ") / "
                + bxCelda + " : ((" + ix + ") - " + (bxCelda - 1) + ") / " + bxCelda + "))";
        String lz = "((" + iz + ") - " + bzCelda + " * ((" + iz + ") >= 0 ? (" + iz + ") / "
                + bzCelda + " : ((" + iz + ") - " + (bzCelda - 1) + ") / " + bzCelda + "))";
        sb.append(String.format("    int %slx = %s;\n", p, lx));
        sb.append(String.format("    int %slz = %s;\n", p, lz));
        sb.append(String.format("    int %sccx = %slx / %d;\n", p, p, cw));
        sb.append(String.format("    int %sccy = (%s - %d) / %d;\n", p, iy, sp.firstY(), ch));
        sb.append(String.format("    int %sccz = %slz / %d;\n", p, p, cw));
        // deltas EXACTOS de vanilla: (bloque - inicio de su celda) / cellSize, en LOCAL.
        sb.append(String.format("    double %sdx = (double)(%slx - %sccx * %d) / (double)%d;\n",
                p, p, p, cw, cw));
        sb.append(String.format("    double %sdy = (double)(%s - (%d + %sccy * %d)) / (double)%d;\n",
                p, iy, sp.firstY(), p, ch, ch));
        sb.append(String.format("    double %sdz = (double)(%slz - %sccz * %d) / (double)%d;\n",
                p, p, p, cw, cw));
        // las 8 esquinas DEL LATTICE (nombres con el slot: dos interpoladores en la misma
        // funcion NO pueden declarar c0..c7 dos veces).
        int[] offX = {0, 1, 0, 1, 0, 1, 0, 1};
        int[] offY = {0, 0, 1, 1, 0, 0, 1, 1};
        int[] offZ = {0, 0, 0, 0, 1, 1, 1, 1};
        String[] cn = new String[8];
        for (int i = 0; i < 8; i++) {
            String name = "c" + slot + "_" + i;
            sb.append(String.format(
                    "    double %s = lat[%d * %d + (%sccx + %d) + %d * (%sccz + %d) + %d * %d * (%sccy + %d)];\n",
                    name, slot, sp.latSize(), p, offX[i], sp.nx(), p, offZ[i],
                    sp.nx(), sp.nz(), p, offY[i]));
            cn[i] = name;
        }
        // Mth.lerp3(dx, dy, dz, n000, n100, n010, n110, n001, n101, n011, n111)
        // = lerp(dz, lerp2(dx,dy,n000,n100,n010,n110), lerp2(dx,dy,n001,n101,n011,n111))
        sb.append(String.format(
                "    double z%sa = mth_lerp(%sdy, mth_lerp(%sdx, %s, %s), mth_lerp(%sdx, %s, %s));\n",
                v, p, p, cn[0], cn[1], p, cn[2], cn[3]));
        sb.append(String.format(
                "    double z%sb = mth_lerp(%sdy, mth_lerp(%sdx, %s, %s), mth_lerp(%sdx, %s, %s));\n",
                v, p, p, cn[4], cn[5], p, cn[6], cn[7]));
        sb.append(String.format("    double %s = mth_lerp(%sdz, z%sa, z%sb);\n", v, p, v, v));
        return v;
    }

    // ---------- splines (FP32) ----------

    @SuppressWarnings({"rawtypes", "unchecked"})
    private String splineFunc(CubicSpline<?, ?> spline) {
        String cached = splineCache.get(spline);
        if (cached != null) return cached;
        String fname = "sp" + splineCache.size();
        splineCache.put(spline, fname);

        if (spline instanceof CubicSpline.Constant cp) {
            functions.append(String.format(
                    "static float %s(int ix, int iy, int iz, __global const uchar* allPerms,"
                            + " __global const double* allOxys, __global const double* allAmps,"
                            + " __global const double* leafParams) {\n    return %s;\n}\n",
                    fname, flit(cp.value())));
            return fname;
        }
        if (spline instanceof CubicSpline.Multipoint) {
            @SuppressWarnings("rawtypes")
            CubicSpline.Multipoint mp = (CubicSpline.Multipoint) spline;
            // coordinate: ToFloatFunction<Point>; en vanilla siempre Spline.Coordinate o constante.
            Object coord = mp.coordinate();
            String coordExpr;
            if (coord instanceof DensityFunctions.Spline.Coordinate sc) {
                DensityFunction f = sc.function().value();
                coordExpr = "(float)" + emitCall(f, "ix", "iy", "iz");
            } else {
                throw new UnsupportedOperationException(
                        "coordenada spline no soportada: " + coord.getClass());
            }

            int len = mp.locations().length;
            StringBuilder locArr = new StringBuilder("__constant float LOC_" + fname.substring(2) + "[] = {");
            StringBuilder derArr = new StringBuilder("__constant float DER_" + fname.substring(2) + "[] = {");
            for (int i = 0; i < len; i++) {
                locArr.append(flit(mp.locations()[i])).append(i + 1 < len ? "," : "");
                derArr.append(flit(mp.derivatives()[i])).append(i + 1 < len ? "," : "");
            }
            locArr.append("};\n");
            derArr.append("};\n");
            functions.append(locArr).append(derArr);

            String[] childCalls = new String[len];
            float[] childLit = new float[len];
            boolean[] hijoEsLit = new boolean[len];
            for (int i = 0; i < len; i++) {
                CubicSpline<?, ?> hijo = (CubicSpline<?, ?>) mp.values().get(i);
                // [DELTA] (2026-10-22) LAS HOJAS CONSTANTES SE INLINAN (`v6 = 0.25f;`).
                // MEDIDO en el arbol real: 390 de los 433 nodos de spline son CONSTANTES, y cada
                // rama emitia una LLAMADA con la lista completa de buffers => ~236 K de los 366 K
                // chars eran eso (y 390 funciones que solo devolvian un literal). Ademas el driver
                // ya no tiene que inlinearlas.
                if (hijo instanceof CubicSpline.Constant cc) {
                    hijoEsLit[i] = true;
                    childLit[i] = cc.value();
                    childCalls[i] = null;
                } else {
                    childCalls[i] = splineFunc(hijo);
                }
            }

            // v6/v7 dependen del intervalo runtime (istart): if-chain de llamadas hijas.
            String argsP = "ix, iy, iz, allPerms, allOxys, allAmps, leafParams";
            StringBuilder v6chain = new StringBuilder();
            StringBuilder v7chain = new StringBuilder();
            for (int i = 0; i < len; i++) {
                String call = hijoEsLit[i] ? flit(childLit[i]) : childCalls[i] + "(" + argsP + ")";
                v6chain.append(i == 0 ? "if" : "else if").append(" (istart == ").append(i).append(") v6 = ").append(call).append(";\n");
                v7chain.append(i == 0 ? "if" : "else if").append(" (istart == ").append(i - 1).append(") v7 = ").append(call).append(";\n");
            }
            String hijo0 = hijoEsLit[0] ? flit(childLit[0])
                    : childCalls[0] + "(" + argsP + ")";
            String hijoN = hijoEsLit[len - 1] ? flit(childLit[len - 1])
                    : childCalls[len - 1] + "(" + argsP + ")";
            // v6: hijo[istart]; v7: hijo[istart+1] (istart en [1, len-2] aqui).
            // Para istart==len-1 no se llega (rama exclusiva), el else-if cubre.

            functions.append(String.format("""
                            static float %1$s(int ix, int iy, int iz, __global const uchar* allPerms,
                                               __global const double* allOxys, __global const double* allAmps,
                                               __global const double* leafParams) {
                                float f = %2$s;
                                int lo = 0, hi = %3$d;
                                while (lo < hi) { int mid = (lo + hi) >> 1; if (f < LOC_%4$s[mid]) hi = mid; else lo = mid + 1; }
                                int istart = lo - 1;
                                if (istart < 0) {
                                    float val = %5$s;
                                    float dv = DER_%4$s[0];
                                    return dv == 0.0f ? val : val + dv * (f - LOC_%4$s[0]);
                                } else if (istart == %3$d - 1) {
                                    float val = %6$s;
                                    float dv = DER_%4$s[%3$d - 1];
                                    return dv == 0.0f ? val : val + dv * (f - LOC_%4$s[%3$d - 1]);
                                } else {
                                    float l1 = LOC_%4$s[istart];
                                    float l2 = LOC_%4$s[istart + 1];
                                    float t = (f - l1) / (l2 - l1);
                                    float v6;
                                    float v7;
                                    %7$s
                                    %8$s
                                    float d4 = DER_%4$s[istart];
                                    float d5 = DER_%4$s[istart + 1];
                                    float f8 = d4 * (l2 - l1) - (v7 - v6);
                                    float f9 = -d5 * (l2 - l1) + (v7 - v6);
                                    return (v6 + t * (v7 - v6)) + t * (1.0f - t) * ((f8) + t * (f9 - f8));
                                }
                            }
                            """,
                    fname, coordExpr, len, fname.substring(2),
                    hijo0, hijoN,
                    v6chain.toString(), v7chain.toString()));
            return fname;
        }
        throw new UnsupportedOperationException("spline node: " + spline.getClass());
    }

    // ---------- splines COMO DATOS (ver CHANGELOG 2026-10-22) ----------

    /**
     * [DELTA] (2026-10-22) Un nodo del arbol de splines, ya aplanado.
     *
     * <p>{@code n == 0} = hoja constante ({@code valor}). Si no: {@code kids} son los ids de los
     * hijos ({@code n + 1} de ellos) y {@code loc}/{@code der} los tramos.
     */
    private record SplineNode(int n, int[] kids, float[] loc, float[] der, float valor, int coordId) {
    }

    /**
     * [DELTA] (2026-10-22) Registra el arbol de splines como DATOS y devuelve el id de la raiz.
     * Devuelve {@code -1} si no aplica, y entonces el llamador usa el camino de CODIGO (nada se
     * contamina: el camino viejo queda byte-identico).
     *
     * <p>Guardas (cada una es un modo de fallo medido o conocido):
     * <ul>
     *   <li>flag {@code -Dorganellium.gpu.splines=data} (ausente = codigo);</li>
     *   <li>sin caches de columna: {@code evalTree} NO llena {@code colScratch}, asi que un arbol
     *       con {@code colSlots != 0} leeria basura (el productor regional ya lo prohibe);</li>
     *   <li>modo SLOTS fuera (sus funciones llevan el puntero {@code lat}: otra firma);</li>
     *   <li>el array privado {@code vals[]} del kernel dimensiona en {@code nNodes}.</li>
     * </ul>
     */
    private int splineData(CubicSpline<?, ?> raiz) {
        if (!SPLINES_DATOS) return -1;
        if (slotParams != null) return -1;
        if (!colSlotInnerFns.isEmpty()) return -1;
        // Una spline CONSTANTE se emite como literal: mas barato que un nodo.
        if (!(raiz instanceof CubicSpline.Multipoint)) return -1;
        if (registrando) return -1;   // una coordenada que contiene splines: esa va como CODIGO
        Integer ya = splineIds.get(raiz);
        if (ya != null) {
            splineUsado = true;
            return ya;
        }
        registrando = true;
        try {
            int id = registrarSpline(raiz);
            if (splineNodes.size() > 1024) {
                LOGGER.warn("[dfcl] splines como datos: {} nodos (tope 1024); camino de CODIGO",
                        splineNodes.size());
                return -1;
            }
            splineUsado = true;
            return id;
        } catch (RuntimeException e) {
            LOGGER.warn("[dfcl] splines como datos NO aplicable ({}); camino de CODIGO", e.toString());
            return -1;
        } finally {
            registrando = false;
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private int registrarSpline(CubicSpline<?, ?> sp) {
        Integer ya = splineIds.get(sp);
        if (ya != null) return ya;
        int id = splineNodes.size();
        splineNodes.add(null);            // reserva el id ANTES de bajar (grafo aciclico)
        splineIds.put(sp, id);
        if (sp instanceof CubicSpline.Constant c) {
            splineNodes.set(id, new SplineNode(0, null, null, null, c.value(), 0));
            return id;
        }
        if (!(sp instanceof CubicSpline.Multipoint mp)) {
            throw new UnsupportedOperationException("nodo spline: " + sp.getClass());
        }
        float[] loc = mp.locations();
        float[] der = mp.derivatives();
        if (loc.length > 64) {
            throw new IllegalStateException("spline con " + loc.length + " tramos");
        }
        int[] kids = new int[loc.length];
        for (int i = 0; i < loc.length; i++) {
            kids[i] = registrarSpline((CubicSpline<?, ?>) mp.values().get(i));
        }
        splineNodes.set(id, new SplineNode(loc.length, kids, loc, der, 0.0f,
                coordId(mp.coordinate())));
        return id;
    }

    /** [DELTA] Id del evaluador de coordenada, UNA por FUNCION (ver el campo `coordIds`). */
    private int coordId(ToFloatFunction<?> coord) {
        if (coord instanceof DensityFunctions.Spline.Coordinate sc) {
            DensityFunction fn = sc.function().value();
            Integer ya = coordIds.get(fn);
            if (ya != null) return ya;
            int id = coordExprs.size();
            coordIds.put(fn, id);
            // Se emite como EXPRESION (una llamada a la funcion del arbol): la definicion de
            // coord_eval va al FINAL de `functions` (las funciones que llama ya existen).
            coordExprs.add(emitCall(fn, "ix", "iy", "iz"));
            return id;
        }
        throw new UnsupportedOperationException("coordenada spline: " + coord.getClass());
    }

    /**
     * [DELTA] (2026-10-22) El POST-ORDEN: los hijos SIEMPRE antes que el padre. Se calcula aqui
     * (Java, recursion sin problema) porque el kernel NO puede recursar.
     *
     * <p>Ademas rellena {@code ini[]}/{@code fin[]}: el tramo CONTIGUO del post-orden que cubre el
     * subarbol de cada nodo. Asi {@code spline_eval} recorre solo SU subarbol (con varias splines
     * en el mismo programa, cada una paga lo suyo).
     */
    private void postOrden(int id, boolean[] hecho, int[] orden, int[] ini, int[] fin, int[] cursor) {
        if (hecho[id]) return;
        hecho[id] = true;
        ini[id] = cursor[0];
        SplineNode sn = splineNodes.get(id);
        if (sn.n() > 0) {
            for (int i = 0; i < sn.n(); i++) {
                postOrden(sn.kids()[i], hecho, orden, ini, fin, cursor);
            }
        }
        orden[cursor[0]++] = id;
        fin[id] = cursor[0];
    }

    /** [DELTA] Los helpers SOLO si algun sitio del arbol usa el camino de datos. */
    private String helpersSplines() {
        if (!splineUsado) return "";
        return SPLINE_HELPERS
                .replace("%SPLINE_VALS%", String.valueOf(splineVals))
                .replace("%SPLINE_NORDEN%", String.valueOf(splineNOrden))
                .replace("%SPLINE_ORDEN%", String.valueOf(splineOrden));
    }

    /** [DELTA] La definicion de {@code coord_eval}: un {@code if} por coordenada registrada. */
    private void emitirCoordEval() {        if (coordExprs.isEmpty()) return;
        StringBuilder ce = new StringBuilder();
        ce.append("static float coord_eval(int cid, int ix, int iy, int iz,\n")
                .append("                        __global const uchar *allPerms,\n")
                .append("                        __global const double *allOxys,\n")
                .append("                        __global const double *allAmps,\n")
                .append("                        __global const double *leafParams) {\n");
        for (int i = 0; i < coordExprs.size(); i++) {
            ce.append("    if (cid == ").append(i).append(") return (float)(")
                    .append(coordExprs.get(i)).append(");\n");
        }
        ce.append("    return 0.0f;\n}\n");
        functions.append("\n").append(ce);
    }

    /**
     * [DELTA] (2026-10-22) La tabla de nodos + el POST-ORDEN al final de {@code leafParams} (el
     * buffer que YA viaja a todas las funciones => cero cambios de firma).
     *
     * <p>Layout por nodo (8 doubles): {@code [n, kidsOff, locOff, derOff, valor, coordId, ini, fin]}.
     * Detras de TODAS las tablas: los datos (ids de hijos, tramos y derivadas) y al final el
     * post-orden, cuya posicion queda en {@code splineOrden} (literal del programa).
     */
    private double[] serializarSplines(double[] previo) {
        int n = splineNodes.size();
        int total = previo.length + n * 8;
        for (SplineNode sn : splineNodes) {
            total += sn.n() == 0 ? 0 : sn.n() * 3;
        }
        int[] orden = new int[n];
        int[] ini = new int[n];
        int[] fin = new int[n];
        int[] cursor = new int[]{0};
        boolean[] hecho = new boolean[n];
        for (int id = 0; id < n; id++) {
            if (!hecho[id]) postOrden(id, hecho, orden, ini, fin, cursor);
        }
        double[] lp = java.util.Arrays.copyOf(previo, total + 1 + n);
        this.splineBase = previo.length;
        int datos = this.splineBase + n * 8;
        int slot = 0;
        for (int id = 0; id < n; id++) {
            SplineNode sn = splineNodes.get(id);
            int b = this.splineBase + id * 8;
            lp[b + 0] = sn.n();
            // b+4: el VALOR si es hoja, el SLOT del scratch denso si es multipunto.
            lp[b + 4] = sn.n() > 0 ? slot++ : sn.valor();
            lp[b + 5] = sn.coordId();
            lp[b + 6] = ini[id];
            lp[b + 7] = fin[id];
            if (sn.n() > 0) {
                // OJO: los offsets van RELATIVOS a splineBase (el kernel lee `base + offset`).
                // Guardarlos absolutos cuenta `base` DOS veces y el kernel lee otra region
                // (sintoma medido: el valor sale constante aunque el arbol viva).
                lp[b + 1] = datos - this.splineBase;
                lp[b + 2] = datos + sn.n() - this.splineBase;
                lp[b + 3] = datos + sn.n() * 2 - this.splineBase;
                for (int i = 0; i < sn.n(); i++) {
                    lp[datos + i] = sn.kids()[i];
                    lp[datos + sn.n() + i] = sn.loc()[i];
                    lp[datos + sn.n() * 2 + i] = sn.der()[i];
                }
                datos += sn.n() * 3;
            }
        }
        this.splineNodos = n;
        this.splineNOrden = n;
        this.splineVals = Math.max(1, slot);
        this.splineOrden = total + 1;
        lp[total] = n;
        for (int t = 0; t < n; t++) {
            lp[this.splineOrden + t] = orden[t];
        }
        LOGGER.info("[dfcl] splines como datos: nodos={} base={} orden={} leafParams={}",
                n, this.splineBase, this.splineNOrden, lp.length);
        return lp;
    }

    // ---------- memoizacion por punto (E1-E4 del estudio del coste) ----------

    /** [DELTA] Topes del scratch de memoizacion: 32 slots x 4 B (fp32) = 128 B por work-item. */
    private static final int MAX_MEMO = 32;

    /**
     * [DELTA] (2026-11-03) T5: PUNTOS POR WORK-ITEM, leidos de la MISMA propiedad que la rejilla.
     *
     * <p><b>POR QUE HAY DOS LECTORES</b>: `OrganelliumGpuDfKernels.workItems(n)` divide la rejilla
     * por K y este compilador emite el bucle del kernel con el mismo K. Si cada uno leyera su
     * propio valor, la rejilla y el kernel dirian cosas distintas (que es exactamente el bug que
     * habia: el flag dividia la rejilla y el kernel no tenia bucle). Las dos lecturas son del
     * MISMO {@code -Dorganellium.gpu.puntosPorHilo}, y las dos son {@code static final}: no pueden
     * discrepar dentro de un proceso. (x_x)
     */
    private static final int PUNTOS_POR_HILO =
            Math.max(1, Integer.getInteger("organellium.gpu.puntosPorHilo", 1));

    /**
     * [DELTA] (2026-11-03) <b>EL LAYOUT DE LA MEMO: {@code transpuesta} (default), {@code franja}
     * o {@code privada}.</b>
     *
     * <p>El buffer de la memo es {@code n x K} floats y hay TRES maneras de indexarlo:
     * <ul>
     *   <li><b>franja</b> ({@code memoBuf[gid * K + k]}, la de siempre): cada work-item tiene su
     *       franja contigua. Una warpa de 32 hilos que lee el slot {@code k} toca 32 direcciones
     *       separadas por {@code K} floats = <b>32 transacciones por acceso</b>, pero los 19 slots
     *       de un hilo caben en UNA linea de 128 B y se reutilizan en L1.</li>
     *   <li><b>transpuesta</b> ({@code memoBuf[k * n + gid]}): los 32 hilos de la warpa leen floats
     *       <b>consecutivos</b> del mismo slot = <b>UNA transaccion</b>, a cambio de 19 lineas
     *       distintas (una por slot) por warpa.</li>
     *   <li><b>privada</b> ({@code __private float memo[K]}): cada work-item su copia en su scratch.
     *       Solo gana si el compilador puede promoverla a registros; con {@code -cl-opt-disable} no
     *       puede y el driver la respalda en memoria por hilo (mismo patron que la franja, mas
     *       ocupacion hundida). Se deja como brazo del A/B, no como default.</li>
     * </ul>
     *
     * <p>Es el patron de acceso que la GPU espera y el que la version de CPU no necesitaba (alli el
     * cache no paga por hilo). {@code organellium.gpu.memo.layout} elige el brazo; el default es el
     * que gana el A/B. Gate: {@code DfClCosteFijoTest} (con QUEMA de reloj, ver el test) +
     * {@code OverworldTreeBitExactTest} (los valores son los mismos: cambia DONDE se guardan, no
     * QUE se guarda). (^o^)
     */
    private static final String MEMO_LAYOUT = layoutMemo();

    /** [DELTA] Lee el layout de la memo ({@code transpuesta} si no hay flag). (o_-) */
    private static String layoutMemo() {
        String v = team.visceral.organellium.glue.config.OrganelliumFlags
                .get("organellium.gpu.memo.layout");
        return v == null || v.trim().isEmpty()
                ? "transpuesta" : v.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * [DELTA] (2026-11-03) T4: que partes del "aligerado" se aplican
     * ({@code organellium.gpu.aligerar}): {@code todo} (default), {@code wrappers}, {@code cse} o
     * {@code off}. Existe para poder medir cada una POR SEPARADO y para apagarlas si alguna
     * cambia un valor: las tres puertas bit-exactas son el juez. (o_-)
     */
    private static final String ALIGERAR = modoAligerar();

    /** [DELTA] Lee el modo del aligerado ({@code todo} si no hay flag). (o_-) */
    private static String modoAligerar() {
        String v = team.visceral.organellium.glue.config.OrganelliumFlags
                .get("organellium.gpu.aligerar");
        return v == null || v.trim().isEmpty()
                ? "todo" : v.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** [DELTA] Colapsar los wrappers pass-through. (o_-) */
    private static final boolean ALIGERAR_WRAPPERS =
            !ALIGERAR.equals("off") && !ALIGERAR.equals("cse");

    /** [DELTA] CSE en las condiciones de los ternarios. (o_-) */
    private static final boolean ALIGERAR_CSE =
            !ALIGERAR.equals("off") && !ALIGERAR.equals("wrappers");

    /** [DELTA] El brazo privado del A/B (ver MEMO_LAYOUT). (o_-) */
    private static final boolean MEMO_PRIVADA = MEMO_LAYOUT.equals("privada");

    /** [DELTA] El brazo transpuesto (el default). (o_-) */
    private static final boolean MEMO_TRANSPUESTA = MEMO_LAYOUT.equals("transpuesta");

    /** [DELTA] La expresion que LEE el slot {@code slot} (kernel y funciones). (o_-) */
    private static String accesoMemo(int slot) {
        if (MEMO_PRIVADA) {
            return "memo[" + slot + "]";
        }
        return MEMO_TRANSPUESTA
                ? "memo[" + slot + " * mn]"
                : "memoBuf[mbase + " + slot + "]";
    }

    /** [DELTA] Los argumentos que la memo anade a cada llamada. (o_-) */
    private static String argsMemo() {
        if (MEMO_PRIVADA) {
            return "memo";
        }
        return MEMO_TRANSPUESTA ? "memo, mn" : "memoBuf, mbase";
    }

    /** [DELTA] Los parametros que la memo anade a cada DEFINICION. (o_-) */
    private static String defsMemo() {
        if (MEMO_PRIVADA) {
            return ", __private double *memo";
        }
        return MEMO_TRANSPUESTA
                ? ", __global double *memo, const int mn"
                : ", __global double *memoBuf, const int mbase";
    }

    /** [DELTA] Donde la memoizacion tiene sitio (el cuerpo del kernel; NO en modo slots ni dev). */
    private boolean memoizable() {
        return MEMO && slotParams == null && deviceName == null && !soloExpresion
                && fnRaiz != null && !aristas.isEmpty();
    }

    /** [DELTA] E1: post-orden del grafo de llamadas (hijos antes que el padre). */
    private void topo(String n, java.util.Set<String> visto, List<String> orden) {
        if (!visto.add(n)) return;
        for (String h : aristas.getOrDefault(n, Map.of()).keySet()) {
            if (h.startsWith("fn")) topo(h, visto, orden);
        }
        orden.add(n);
    }

    /** [DELTA] Coste del subarbol de una funcion (memoizado: el grafo es aciclico). */
    private double costoSubarbol(String n, Map<String, Double> costo) {
        Double ya = costo.get(n);
        if (ya != null) return ya;
        double c = costePropio.getOrDefault(n, 1);
        costo.put(n, c);
        for (String h : aristas.getOrDefault(n, Map.of()).keySet()) {
            if (h.startsWith("fn")) c += costoSubarbol(h, costo);
        }
        costo.put(n, c);
        return c;
    }

    /**
     * [DELTA] (2026-10-22) E1-E3: elige los nodos a memoizar y devuelve el bloque de LLENADO.
     *
     * <p>LA CUENTA (E1): multiplicidad por punto = suma de los caminos que llegan al nodo. Se
     * calcula en orden topologico (cada nodo UNA vez: re-correr el BFS por camino da numeros
     * astronomicos — el mismo error que tuvo el instrumento en Python).
     *
     * <p>LA ELECCION (E2): {@code score = (multiplicidad - 1) x coste del subarbol} — lo que se
     * ahorra es re-evaluar ese subarbol en cada camino.
     *
     * <p>EL LLENADO (E3): en POST-ORDEN (los hijos ya estan en {@code memo[]}), con el scratch
     * {@code __private double memo[N]} por work-item. En fp32 la conversion textual lo deja en
     * {@code float}.
     *
     * <p>[DELTA] (2026-11-03) <b>EL LAYOUT: TRANSPUESTO ({@code memoBuf[k*n + gid]}).</b> Antes
     * era una franja por work-item ({@code memoBuf[gid*K + k]}): 19 slots = 76 B por punto y
     * <b>144 accesos a memoria por punto</b>, cada uno con los 32 hilos de la warpa apuntando a 32
     * franjas distintas => 32 transacciones por acceso. Transpuesta, los 32 hilos leen floats
     * CONSECUTIVOS del mismo slot => una transaccion. La informacion es la misma; el trafico, 32
     * veces menor. Es el patron que la CPU no necesitaba (alli el cache no cobra por hilo).
     *
     * <p><b>LO QUE SE PROBO ANTES Y NO FUNCIONA</b> (medido, 16384 puntos, GTX 1060, fp32):
     * {@code __private float memo[19]} por work-item. <b>25,22 -&gt; 89,41 ms (3,5x PEOR)</b>. Con
     * {@code -cl-opt-disable} (el optimizador de NVIDIA muere en este kernel, WG-C) el array
     * privado NO se promueve a registros y el driver lo respalda en scratch por hilo: mismo patron
     * sin coalescer que la franja, mas una ocupacion hundida por los 76 B por work-item. La
     * memoria privada solo gana cuando el compilador puede desenrollar y asignar registros, y aqui
     * no puede. Se deja escrito para no volver a intentarlo. (x_x)
     */
    private String prepararMemo() {
        // [DELTA] (2026-10-26) LA MEMO Y `col_fill` NO PUEDEN COEXISTIR (hoy). Las funciones
        // memoizadas crecen DOS parametros (`memoBuf, mbase`) y el kernel `col_fill` no los tiene
        // ni tiene buffer donde escribir: el cuerpo del col_fill las llama con 11 argumentos.
        // MEDIDO (2026-10-26): `too few arguments to function call, expected 13, have 11` x ~1000
        // => `clBuildProgram err=-11`, 1083 errores, y el juego NO ARRANCA con la cache de
        // binarios fria (llevaba dias corriendo sobre un .clbin viejo que ocultaba esto).
        // La memo es un truco POR PUNTO; en un arbol con slots de columna se evalua una vez por
        // columna y no aporta. Se apaga hasta que `col_fill` reciba su propio buffer. (o_O)
        if (!colSlotInnerFns.isEmpty()) {
            LOGGER.info("[dfcl] MEMO omitida: el arbol tiene {} slots de columna y `col_fill` no "
                    + "puede hospedar la memoizacion (ver prepararMemo)", colSlotInnerFns.size());
            return "";
        }
        List<String> orden = new ArrayList<>();
        topo(fnRaiz, new java.util.HashSet<>(), orden);
        Map<String, Double> mult = new HashMap<>();
        mult.put(fnRaiz, 1.0);
        for (int i = orden.size() - 1; i >= 0; i--) {      // padres primero
            String n = orden.get(i);
            double w = mult.getOrDefault(n, 0.0);
            if (w <= 0.0) continue;
            for (Map.Entry<String, Integer> e : aristas.getOrDefault(n, Map.of()).entrySet()) {
                if (!e.getKey().startsWith("fn")) continue;
                mult.merge(e.getKey(), w * e.getValue(), (a, b) -> Math.min(1e12, a + b));
            }
        }
        Map<String, Double> costo = new HashMap<>();
        List<String> cand = new ArrayList<>();
        for (String n : orden) {
            if (!n.startsWith("fn")) continue;
            if (mult.getOrDefault(n, 0.0) < 2.0) continue;
            if (noMemo.contains(n)) continue;   // esquinas / coords cuantizadas
            cand.add(n);
        }
        cand.sort((a, b) -> Double.compare(
                (mult.getOrDefault(b, 1.0) - 1) * costoSubarbol(b, costo),
                (mult.getOrDefault(a, 1.0) - 1) * costoSubarbol(a, costo)));
        int k = Math.min(MAX_MEMO, cand.size());
        for (int i = 0; i < k; i++) {
            memoSubs.put(cand.get(i), i);
        }
        if (memoSubs.isEmpty()) {
            return "";
        }
        StringBuilder fill = new StringBuilder();
        double ahorro = 0;
        for (String n : orden) {                            // POST-ORDEN: hijos antes
            Integer slot = memoSubs.get(n);
            if (slot == null) continue;
            ahorro += (mult.getOrDefault(n, 1.0) - 1) * costoSubarbol(n, costo);
            fill.append("    ").append(accesoMemo(slot)).append(" = ").append(n)
                    .append("(ix, iy, iz, allPerms, allOxys, allAmps, leafParams, ")
                    .append(argsMemo()).append(");\n");
        }
        StringBuilder top = new StringBuilder();
        for (Map.Entry<String, Integer> e : memoSubs.entrySet()) {
            top.append(String.format(" %s x%.0f (slot %d)", e.getKey(),
                    mult.getOrDefault(e.getKey(), 1.0), e.getValue()));
        }
        LOGGER.info("[dfcl] MEMO: {} slots, ahorro estimado {} sentencias/punto |{}",
                k, String.format("%.0f", ahorro), top);
        return fill.toString();
    }

    /**
     * [DELTA] Sustituye las llamadas a los nodos memoizados por la lectura del slot.
     *
     * <p>[DELTA] (2026-10-26) <b>UN SOLO BARRIDO.</b> Antes era un {@code replaceAll} POR NODO
     * MEMOIZADO sobre el texto ENTERO: 32 patrones con dos lookbehinds recorriendo 284 KB cada
     * uno. MEDIDO en el arbol overworld real (`DfClCompileCostTest`): {@code emit=5-8 ms} y
     * <b>{@code finish=234-282 ms}</b> de 242-308 totales =&gt; el 90 % del coste de compilar era
     * esta sustitucion. Ahora se busca {@code fnNN(} una vez y se consulta el mapa.
     *
     * <p>Las dos condiciones del regex viejo se conservan a mano: <b>limite de palabra</b> antes
     * de {@code fn} y <b>no tocar las DEFINICIONES</b> ({@code static float fn11(...)}), que sin
     * esto se convertian en {@code static float memo[11] {...}} ("expected ';' after top level
     * declarator", medido). Se exige ademas que no haya parentesis anidados dentro de la llamada
     * (el {@code [^()]*} del regex viejo tampoco los admitia: reemplazar media llamada rompe el
     * fuente). (•_•)
     */
    private String aplicarMemo(String txt) {
        if (memoSubs.isEmpty()) {
            return txt;
        }
        StringBuilder out = new StringBuilder(txt.length());
        final int n = txt.length();
        int last = 0;
        int i = 0;
        while (i < n) {
            int p = txt.indexOf("fn", i);
            if (p < 0) {
                break;
            }
            if (p > 0) {
                char prev = txt.charAt(p - 1);
                if (Character.isLetterOrDigit(prev) || prev == '_') {
                    i = p + 2;
                    continue;
                }
            }
            int q = p + 2;
            while (q < n && Character.isDigit(txt.charAt(q))) {
                q++;
            }
            if (q == p + 2 || q >= n || txt.charAt(q) != '(') {
                i = p + 2;
                continue;
            }
            Integer slot = memoSubs.get(txt.substring(p, q));
            if (slot == null || esDefinicion(txt, p)) {
                i = q;
                continue;
            }
            int close = txt.indexOf(')', q);
            if (close < 0) {
                i = q;
                continue;
            }
            boolean anidado = false;
            for (int k = q + 1; k < close; k++) {
                if (txt.charAt(k) == '(') {
                    anidado = true;
                    break;
                }
            }
            if (anidado) {
                i = q;
                continue;
            }
            out.append(txt, last, p);
            out.append(accesoMemo(slot.intValue()));
            last = close + 1;
            i = last;
        }
        if (last == 0) {
            return txt;
        }
        out.append(txt, last, n);
        return out.toString();
    }

    /** true si en {@code p} empieza una DEFINICION ({@code static float fnNN(} / {@code double}). */
    private static boolean esDefinicion(String txt, int p) {
        return (p >= 13 && txt.startsWith("static float ", p - 13))
                || (p >= 14 && txt.startsWith("static double ", p - 14));
    }

    // ---------- empaquetado hojas ----------

    private int registerLeaf(NormalNoise nn) {
        try {
            PerlinNoise first = (PerlinNoise) fNNFirst.get(nn);
            PerlinNoise second = (PerlinNoise) fNNSecond.get(nn);
            double vf = (double) fNNValueFactor.get(nn);
            Packed p1 = packPerlin(first);
            Packed p2 = packPerlin(second);
            if (TRACE) {
                LOGGER.info("[dfcl] hoja {}: nl1={} nl2={} lowIn={} lowVal={} vf={}",
                        leafOrder.size(), p1.numLevels(), p2.numLevels(), p1.lowIn(), p1.lowVal(),
                        vf);
            }
            append(p1);
            append(p2);
            leafOrder.add(nn);
            return leafOrder.size() - 1;
        } catch (Throwable t) {
            throw new IllegalStateException("registro hoja", t);
        }
    }


    // Hojas blended: indices por hoja guardados para finish()
    private final List<net.minecraft.world.level.levelgen.synth.BlendedNoise> blendedOrder = new ArrayList<>();

    private int registerBlended(net.minecraft.world.level.levelgen.synth.BlendedNoise bn) {
        try {
            PerlinNoise main = (PerlinNoise) fBNMain.get(bn);
            PerlinNoise min = (PerlinNoise) fBNMin.get(bn);
            PerlinNoise max = (PerlinNoise) fBNMax.get(bn);
            append(packPerlin(main));
            append(packPerlin(min));
            append(packPerlin(max));
            leafOrder.add(null); // marcador no-normal
            blendedOrder.add(bn);
            // FIX colision leafParams: retornar el indice del SLOT EN leafOrder
            // (donde finish() escribe), NO el indice dentro de blendedOrder.
            // Con hojas de ruido antes del blended, ambos difieren -> el kernel
            // leia la region de otra hoja -> NaN masivo (culpable G3c, 44% divergente).
            return leafOrder.size() - 1;
        } catch (Throwable t) {
            throw new IllegalStateException("registro blended", t);
        }
    }

    private record Packed(int numLevels, byte[][] tables, double[][] oxys, double[] amps,
                          double lowIn, double lowVal) {
    }

    private Packed packPerlin(PerlinNoise noise) throws Exception {
        Object arrObj = fPNLevels.get(noise);
        int len = java.lang.reflect.Array.getLength(arrObj);
        DoubleList ampsDL = (DoubleList) fPAmplitudes.get(noise);
        double lowIn = (double) fPLowIn.get(noise);
        double lowVal = (double) fPLowVal.get(noise);
        byte[][] tables = new byte[len][];
        double[][] oxys = new double[len][];
        double[] amps = new double[len];
        for (int i = 0; i < len; i++) {
            amps[i] = ampsDL.getDouble(i);
            var in = (net.minecraft.world.level.levelgen.synth.ImprovedNoise)
                    java.lang.reflect.Array.get(arrObj, i);
            if (in == null) continue;
            tables[i] = (byte[]) fImpPerm.get(in);
            oxys[i] = new double[]{fImpXo.getDouble(in), fImpYo.getDouble(in), fImpZo.getDouble(in)};
        }
        return new Packed(len, tables, oxys, amps, lowIn, lowVal);
    }

    private void append(Packed p) {
        for (int i = 0; i < p.numLevels(); i++) {
            permBlobs.add(p.tables()[i] != null ? p.tables()[i] : new byte[256]);
            oxyBlobs.add(p.oxys()[i] != null ? p.oxys()[i] : new double[]{0, 0, 0});
            ampBlobs.add(new double[]{p.amps()[i]});
            levelOffset++;
        }
    }

    private static String lit(double d) {
        // Delegado a Cytoplasm (paridad centralizada): hex-float round-trip exacto.
        return team.visceral.cytoplasm.parity.HexLiteral.smart(d);
    }

    private static String flit(float f) {
        // Delegado a Cytoplasm: hex-float float con sufijo f.
        return team.visceral.cytoplasm.parity.HexLiteral.c99(f);
    }

    /**
     * [DELTA] (2026-11-03) `restrict` EN TODOS LOS PUNTEROS `__global` DEL PROGRAMA.
     *
     * <p><b>POR QUE</b>: el kernel escribe la memo por punto ({@code memoBuf[mbase + K] = fnX(...)})
     * y las funciones LEEN {@code leafParams}, {@code allPerms}, {@code allOxys} y {@code allAmps}
     * — todos {@code __global}. Sin {@code restrict}, el compilador <b>tiene que suponer que
     * escriben en la misma memoria</b>, asi que cada escritura de la memo le obliga a RECARGAR los
     * cuatro punteros (y lo que haya detras) antes de la siguiente lectura: se cae el solapamiento
     * de memoria y con el la razon por la que esto es una GPU.
     *
     * <p>Es seguro: el host los crea como buffers DISTINTOS ({@code evalLotesDirecto} pide uno por
     * concepto a la arena). {@code colScratch} lo escribe otro kernel, no este.
     *
     * <p>Gate: {@code DfClCosteFijoTest} (el mismo arbol con y sin el flag) y
     * {@code OverworldTreeBitExactTest} (los valores no cambian: {@code restrict} es una promesa
     * de alias, no de aritmetica). (o_O)
     */
    public static final boolean RESTRICT = team.visceral.organellium.glue.config
            .OrganelliumFlags.getBoolean("organellium.gpu.restrict", true);

    private static final java.util.regex.Pattern PUNTERO_GLOBAL = java.util.regex.Pattern
            .compile("__global(\\s+const)?\\s+(\\w+)\\s*\\*\\s*(\\w+)");

    /** [DELTA] Anade `restrict` a cada puntero `__global` (idempotente). (o_-) */
    private static String conRestrict(String src) {
        if (!RESTRICT || src == null || src.isEmpty()) {
            return src;
        }
        var m = PUNTERO_GLOBAL.matcher(src);
        return m.replaceAll(mr -> "__global" + (mr.group(1) == null ? "" : mr.group(1))
                + " " + mr.group(2) + " *restrict " + mr.group(3));
    }

    // ---------- T4: aligerar el arbol (2026-11-03) ----------

    /**
     * [DELTA] Una funcion cuyo cuerpo es SOLO un reenvio IDENTIDAD a otra.
     *
     * <p>OJO: tiene que ser identidad ({@code fn30(cx,cy,cz,allPerms,allOxys,allAmps,leafParams)}).
     * Un wrapper que FIJA una coordenada ({@code return fn30(cx, 0, cz, ...)}) parece lo mismo y no
     * lo es: al colapsarlo, sus llamadas pasarian su propia y donde el original ponia un literal.
     * Medido el 2026-11-03: con {@code [^;]*} a secas, los tres bit-exactos se pusieron rojos.
     * (x_x)
     */
    private static final java.util.regex.Pattern WRAPPER = java.util.regex.Pattern.compile(
            "static (?:float|double) (fn\\d+)\\([^)]*\\) \\{\\s*return (fn\\d+)\\("
                    + "cx,cy,cz,allPerms,allOxys,allAmps,leafParams\\);\\s*\\}\\s*");

    /** [DELTA] Una llamada sin parentesis anidados (el mismo contrato que `aplicarMemo`). (o_-) */
    private static final java.util.regex.Pattern LLAMADA = java.util.regex.Pattern.compile(
            "fn\\d+\\([^()]*\\)");

    /**
     * [DELTA] (2026-11-03) T4: ADELGAZAR EL ARBOL EMITIDO.
     *
     * <p><b>POR QUE</b> (medido): el coste del kernel es proporcional al <b>numero de funciones</b>
     * — 157 funciones dan 7,5 us/punto y 51 dan 1,28 us/punto — y NO al layout de la memo
     * (transpuesta ~ franja; privada 5,7x peor) ni al numero de sentencias. Con
     * {@code -cl-opt-disable} (el optimizador de NVIDIA muere en este kernel) cada funcion deja su
     * marco en la memoria local del work-item: menos funciones = menos scratch = mas ocupacion.
     *
     * <p>Dos transformaciones, las dos PURAS (no cambian ningun valor):
     * <ol>
     *   <li><b>colapsar wrappers</b>: {@code fn29(...) { return fn30(...); }} desaparece y sus
     *       llamadas pasan a {@code fn30}. El emisor crea una funcion por cada nodo del router,
     *       incluidos los que solo reenvian (14 en el arbol del tablero). Una cadena de wrappers
     *       es una CADENA, no un arbol: colapsarla no puede reventar la multiplicidad.</li>
     *   <li><b>CSE en las condiciones</b>: el emisor repite la misma llamada dos veces en un
     *       ternario ({@code (fn139(..) >= -60.0f && fn139(..) < 321.0f) ? .. : ..}, 21 sitios).
     *       Se hoistea a una temporal. Solo en la CONDICION (siempre se evalua): hoistear una rama
     *       del ternario cambiaria cuantas veces se evalua.</li>
     * </ol>
     *
     * <p>El grafo de llamadas ({@code aristas}/{@code costePropio}/{@code noMemo}) se REMAPEa con
     * los mismos nombres: si la memo eligiera un nodo colapsado, el relleno llamaria a una funcion
     * que ya no existe ("undeclared identifier") y el build entero se cae.
     *
     * <p>Gate: {@code OverworldTreeBitExactTest}, {@code G3b1BitExactTest},
     * {@code BlendedNoiseBitExactTest} (bit-exactos) + {@code DfClCosteFijoTest} (el numero).
     * (^o^)
     *
     * @return {@code {fuente, expresionRaiz}}.
     */
    private String[] aligerar(String funcs, String raiz) {
        // ---- 1. wrappers pass-through ----
        Map<String, String> colapsa = new HashMap<>();
        var m = WRAPPER.matcher(funcs);
        while (m.find()) {
            colapsa.put(m.group(1), m.group(2));
        }
        int wrappers = 0;
        if (ALIGERAR_WRAPPERS && !colapsa.isEmpty()) {
            wrappers = colapsa.size();
            // Cadenas: fn29 -> fn30 -> fn31 => fn29 -> fn31 (fixpoint).
            for (String k : new ArrayList<>(colapsa.keySet())) {
                String v = colapsa.get(k);
                for (int i = 0; i < 16 && colapsa.containsKey(v); i++) {
                    v = colapsa.get(v);
                }
                colapsa.put(k, v);
            }
            funcs = WRAPPER.matcher(funcs).replaceAll("");
            for (var e : colapsa.entrySet()) {
                funcs = funcs.replace(e.getKey() + "(", e.getValue() + "(");
                raiz = raiz.replace(e.getKey() + "(", e.getValue() + "(");
            }
            // ---- remapear el grafo para la memo ----
            Map<String, Map<String, Integer>> nuevo = new HashMap<>();
            for (var e : aristas.entrySet()) {
                String padre = colapsa.getOrDefault(e.getKey(), e.getKey());
                Map<String, Integer> dst = nuevo.computeIfAbsent(padre, k -> new HashMap<>());
                for (var h : e.getValue().entrySet()) {
                    String hijo = colapsa.getOrDefault(h.getKey(), h.getKey());
                    if (!hijo.startsWith("fn")) {
                        continue;
                    }
                    dst.merge(hijo, h.getValue(), Integer::sum);
                }
            }
            aristas.clear();
            aristas.putAll(nuevo);
            for (String k : colapsa.keySet()) {
                costePropio.remove(k);
                noMemo.remove(k);
            }
            if (fnRaiz != null) {
                fnRaiz = colapsa.getOrDefault(fnRaiz, fnRaiz);
            }
        }
        // ---- 2. CSE de llamadas repetidas en la CONDICION de un ternario ----
        String[] lineas = funcs.split("\n", -1);
        int hoisteos = 0;
        StringBuilder sb = new StringBuilder(funcs.length());
        for (String linea : lineas) {
            if (!ALIGERAR_CSE || linea.startsWith("static ") || linea.indexOf('?') < 0) {
                sb.append(linea).append('\n');
                continue;
            }
            int q = linea.indexOf('?');
            String cond = linea.substring(0, q);
            var lm = LLAMADA.matcher(cond);
            Map<String, Integer> cuenta = new java.util.LinkedHashMap<>();
            while (lm.find()) {
                cuenta.merge(lm.group(), 1, Integer::sum);
            }
            String nueva = linea;
            StringBuilder pre = new StringBuilder();
            for (var e : cuenta.entrySet()) {
                if (e.getValue() < 2) {
                    continue;
                }
                String t = nextVar();
                pre.append("    double ").append(t).append(" = ").append(e.getKey())
                        .append(";\n");
                nueva = nueva.replace(e.getKey(), t);
                hoisteos++;
            }
            sb.append(pre).append(nueva).append('\n');
        }
        if (hoisteos == 0 && wrappers == 0) {
            return new String[]{funcs, raiz};
        }
        LOGGER.info("[dfcl] ALIGERADO: {} wrappers colapsados, {} llamadas hoisteada(s)"
                + " ({} -> {} chars)", wrappers, hoisteos, functions.length(), sb.length());
        return new String[]{sb.toString(), raiz};
    }

    private Compiled finish(String resultExpr) {
        // [DELTA] (2026-10-22) splines como datos: la definicion de coord_eval va al FINAL de
        // `functions` (llama a las funciones del arbol, que ya existen) y se emite ANTES de
        // ensamblar el programa.
        if (splineUsado) emitirCoordEval();
        // [DELTA] (2026-11-03) T4: ADELGAZAR EL ARBOL ANTES DE MEMOIZAR.
        // POR QUE AQUI Y NO EN EL EMISOR: el coste del kernel es proporcional al NUMERO DE
        // FUNCIONES (medido: 157 fns = 7,5 us/punto, 51 fns = 1,28 us/punto), no al numero de
        // sentencias ni al layout de la memo (probado: transpuesta ~ franja, privada 5,7x peor).
        // Con `-cl-opt-disable` cada funcion tiene su marco en memoria local: menos funciones =
        // menos scratch por work-item = mas ocupacion. Y el grafo de llamadas tiene que quedar
        // coherente para que la memo no elija un nodo que ya no existe. (^o^)
        String funcsTxt = functions.toString();
        if (memoizable()) {
            String[] aligerado = aligerar(funcsTxt, resultExpr);
            funcsTxt = aligerado[0];
            resultExpr = aligerado[1];
        }
        // [DELTA] (2026-10-22) E1-E4: memoizacion por punto de los nodos compartidos. Se hace
        // AQUI (con todas las aristas ya registradas) y ANTES de ensamblar.
        String memoFill = "";
        if (memoizable()) {
            memoFill = prepararMemo();
            funcsTxt = aplicarMemo(funcsTxt);
            resultExpr = aplicarMemo(resultExpr);
        }
        double[] leafParams = new double[Math.max(1, leafOrder.size() * LEAF_STRIDE)];
        int cursor = 0;
        try {
            int blendedIdx = 0;
            for (int i = 0; i < leafOrder.size(); i++) {
                NormalNoise nn = leafOrder.get(i);
                if (nn == null) {
                    // hoja BlendedNoise: [2, offMain, nlMain, nlMin, nlMax, lowIn, lowVal, xzMult, yMult, xzFac, yFac, smear]
                    net.minecraft.world.level.levelgen.synth.BlendedNoise bn = blendedOrder.get(blendedIdx++);
                    try {
                        PerlinNoise main = (PerlinNoise) fBNMain.get(bn);
                        PerlinNoise min = (PerlinNoise) fBNMin.get(bn);
                        PerlinNoise max = (PerlinNoise) fBNMax.get(bn);
                        int nlM = levelCount(main);
                        int nlMin = levelCount(min);
                        int nlX = levelCount(max);
                        int b = i * LEAF_STRIDE;
                        leafParams[b + 0] = 2;
                        leafParams[b + 1] = cursor;
                        leafParams[b + 2] = nlM;
                        leafParams[b + 3] = nlMin;
                        leafParams[b + 4] = nlX;
                        leafParams[b + 5] = lowInOf(main);
                        leafParams[b + 6] = lowValOf(main);
                        leafParams[b + 7] = (double) fBNXzMult.get(bn);
                        leafParams[b + 8] = (double) fBNYMult.get(bn);
                        leafParams[b + 9] = (double) fBNXzFac.get(bn);
                        leafParams[b + 10] = (double) fBNYFac.get(bn);
                        leafParams[b + 11] = (double) fBNSmear.get(bn);
                        cursor += nlM + nlMin + nlX;
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    continue;
                }
                PerlinNoise first = (PerlinNoise) fNNFirst.get(nn);
                PerlinNoise second = (PerlinNoise) fNNSecond.get(nn);
                double vf = (double) fNNValueFactor.get(nn);
                int nl = levelCount(first);
                leafParams[i * LEAF_STRIDE + 0] = 1;
                leafParams[i * LEAF_STRIDE + 1] = cursor;
                leafParams[i * LEAF_STRIDE + 2] = nl;
                leafParams[i * LEAF_STRIDE + 3] = lowInOf(first);
                leafParams[i * LEAF_STRIDE + 4] = lowValOf(first);
                leafParams[i * LEAF_STRIDE + 5] = vf;
                cursor += nl + levelCount(second);
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        // [DELTA] (2026-10-22) SPLINES COMO DATOS: la tabla de nodos + el post-orden van al final
        // de leafParams (mismo buffer, cero cambios de firma). De aqui salen splineBase,
        // splineNodos, splineNOrden y splineOrden, que se cuecen como literales en el programa.
        if (splineUsado) {
            leafParams = serializarSplines(leafParams);
        }

        byte[] perms = concatBytes(permBlobs);
        double[] oxys = concatDoubles(oxyBlobs);
        double[] amps = concatDoubles(ampBlobs);
        if (perms.length == 0) {
            perms = new byte[256];
            oxys = new double[]{0, 0, 0};
            amps = new double[]{0};
        }

        // Firma extendida sobre el fuente ENSAMBLADO COMPLETO (funciones generadas
        // Y helpers del template): llamadas y definiciones deben crecer JUNTAS.
        // Leccion: leaf_eval/blended_eval viven en el TEMPLATE; si solo extiendo
        // functions.toString(), las defs quedan cortas -> undeclared identifier.
        int nSlots = colSlotInnerFns.size();
        StringBuilder colFillBody = new StringBuilder();
        for (int s = 0; s < nSlots; s++) {
            // FlatCache: vanilla evalua en (quart(bx), 0.0, quart(bz)) [pin Y=0].
            // Cache2D: primera-Y-de-la-columna (cyCol) - first-Y-wins del llenado.
            String coordsExpr = colSlotIsFlat.get(s)
                    ? "(((int)bx >> 2) << 2), 0.0, (((int)bz >> 2) << 2)"
                    : "bx, cyCol, bz";
            colFillBody.append(String.format(
                    "colScratch[%d * 25 + gid] = %s(%s, allPerms, allOxys, allAmps, leafParamsCol, colScratch, gBaseX, gBaseZ, cellW);%n            ",
                    s, colSlotInnerFns.get(s), coordsExpr));
        }

        // [DELTA] (2026-10-21) MODO SLOTS (la medula del coral): el programa es el HEADER
        // (los helpers: mth_lerp, leaf_eval, ...) + las funciones del arbol (con la firma de
        // slots) + el kernel `upsample`. NO se aplican los reemplazos de colScratch (son del
        // otro modo y corromperian la firma de las funciones de aqui).
        if (slotParams != null) {
            String header = KERNEL_TEMPLATE.substring(0, KERNEL_TEMPLATE.indexOf("__FUNCS__"));
            String srcOutSlots = header + funcsTxt
                    + UPSAMPLE_KERNEL.replace("__RESULT__", resultExpr);
            // [DELTA] (2026-10-22) El placeholder de los helpers se BLANQUEA siempre: en modo
            // slots el camino de datos no aplica (splineData devuelve -1) pero el texto del
            // template viajaria literal y el driver daria "expected expression".
            srcOutSlots = srcOutSlots.replace("__SPLINE_HELPERS__", "");
            // [DELTA] (2026-11-03) Las hojas especializadas (ver LEAF_BAKE) y la reescritura de
            // los puntos de llamada. Va ANTES de `arreglarFirmas`: es ese paso el que anade los
            // argumentos de la memo a las firmas Y a las llamadas, y tiene que ver el nombre
            // definitivo (`leaf_<i>`) en los dos lados. (^o^)
            srcOutSlots = especializarHojas(
                    srcOutSlots.replace("__LEAF_EVAL__", leafEvalBlock(leafParams)));
            // [DELTA] (2026-10-21) REGLA DEL GENERAL: el coral es GPU f32. La conversion se
            // aplica AQUI TAMBIEN: antes se le escapaba al programa de slots (que se ensambla
            // aparte) => la medula salia en fp64 mientras el resto del camino era fp32 (mezclar
            // precisiones en la misma magnitud es la forma mas sutil de romper la coherencia).
            srcOutSlots = aplicarFp32(srcOutSlots);
            LOGGER.info("[W-GPU dfcl] modo SLOTS: fillers={} latSize={} programa={} chars"
                            + " colSlots={} (0 = ColCache no tendria NADA que cachear)",
                    fillerOrder.size(), slotParams.latSize(), srcOutSlots.length(),
                    colSlotInnerFns.size());
            // [DELTA] (2026-10-26) VOLCADO DEL KERNEL `upsample` (srcOutSlots), donde vive la
            // EXPRESION del arbol: es lo que dice si el arbol del JUEGO (JSON del jar) y el del
            // TEST (datagen) son el mismo. Medido: 22.621 chars en el juego y 22.651 en el test.
            // Se ato a `organellium.gpu.profiling` porque `organellium.dfcl.dump` NO llega al JVM
            // del juego (landmine del reforward), y a `java.io.tmpdir` porque el juego corre en
            // `run/` y una ruta relativa se pierde. (o_O)
            String tag = System.getProperty("organellium.dfcl.dump");
            if (tag == null && Boolean.getBoolean("organellium.gpu.profiling")) {
                tag = "juego";
            }
            if (tag != null && !tag.isEmpty()) {
                try {
                    java.nio.file.Path p = java.nio.file.Path.of(
                            System.getProperty("java.io.tmpdir"), "upsample_" + tag + ".cl");
                    java.nio.file.Files.writeString(p, srcOutSlots);
                    LOGGER.info("[W-GPU dfcl] upsample volcado a {} ({} chars)",
                            p, srcOutSlots.length());
                } catch (Throwable t) {
                    LOGGER.warn("[W-GPU dfcl] volcado de upsample fallo: {}", t.toString());
                }
            }
            java.util.List<DensityFunction> innerDfsSlots = new java.util.ArrayList<>();
            for (String fn : colSlotInnerFns) {
                for (var e : funcCache.entrySet()) {
                    if (e.getValue().equals(fn)) {
                        innerDfsSlots.add(e.getKey());
                        break;
                    }
                }
            }
            return new Compiled(srcOutSlots, leafOrder, perms, oxys, amps, leafParams, nSlots,
                    innerDfsSlots, new java.util.ArrayList<>(colSlotIsFlat), fillerOrder, true);
        }

        // [DELTA] (2026-10-23) MODO EXPRESION: el arbol se emite UNA vez como macro para que el
        // kernel llamante lo use DENTRO de su bucle (el grafo de llamadas queda como el de
        // `df_eval`, que si corre). Llamarlo como funcion desde un bucle hace que el driver rechace
        // el kernel al lanzarlo (-5 con 4 work-items en 200 ms, medido).
        if (soloExpresion) {
            String header = KERNEL_TEMPLATE.substring(0, KERNEL_TEMPLATE.indexOf("__FUNCS__"));
            String srcExp = header + funcsTxt + "\n#define SUP_EXPR " + resultExpr + "\n";
            srcExp = srcExp.replace("__SPLINE_HELPERS__", helpersSplines());
            // [DELTA] (2026-11-03) Hojas especializadas (ver LEAF_BAKE). (^o^)
            srcExp = especializarHojas(
                    srcExp.replace("__LEAF_EVAL__", leafEvalBlock(leafParams)));
            if (splineUsado) {
                srcExp = srcExp.replace("%SPLINE_BASE%", String.valueOf(splineBase));
            }
            srcExp = arreglarFirmas(srcExp, nSlots > 0);
            srcExp = fp32 ? aplicarFp32(srcExp) : srcExp;
            LOGGER.info("[W-GPU dfcl] expresion: hojas={} chars={} fp32={}", leafOrder.size(),
                    srcExp.length(), fp32);
            return new Compiled(srcExp, leafOrder, perms, oxys, amps, leafParams, nSlots,
                    new java.util.ArrayList<>(), new java.util.ArrayList<>(), fillerOrder, fp32);
        }

        // [DELTA] (2026-10-21) MODO FUNCION DE DISPOSITIVO (el riÃ±on): el preludio + las
        // funciones del arbol + UNA funcion con el nombre pedido (sin kernel) => el kernel
        // que la llame se concatena DESPUES y puede llamarla por bloque.
        if (deviceName != null) {
            String header = KERNEL_TEMPLATE.substring(0, KERNEL_TEMPLATE.indexOf("__FUNCS__"));
            String srcDev = header + funcsTxt
                    + "static double " + deviceName + "(int ix, int iy, int iz,"
                    + " __global const uchar *allPerms, __global const double *allOxys,"
                    + " __global const double *allAmps, __global const double *leafParams,"
                    + " __global const double *colScratch,"
                    + " const int gBaseX, const int gBaseZ, const int cellW) {\n"
                    + memoFill
                    + "    return " + resultExpr + ";\n"
                    + "}\n";
            srcDev = srcDev.replace("__SPLINE_HELPERS__", helpersSplines());
            // [DELTA] (2026-11-03) Hojas especializadas (ver LEAF_BAKE). (^o^)
            srcDev = especializarHojas(
                    srcDev.replace("__LEAF_EVAL__", leafEvalBlock(leafParams)));
            if (splineUsado) {
                srcDev = srcDev.replace("%SPLINE_BASE%", String.valueOf(splineBase));
            }
            srcDev = arreglarFirmas(srcDev, nSlots > 0);
            srcDev = fp32 ? aplicarFp32(srcDev) : srcDev;
            LOGGER.info("[W-GPU dfcl] funcion de dispositivo '{}': hojas={} chars={} fp32={}",
                    deviceName, leafOrder.size(), srcDev.length(), fp32);
            return new Compiled(srcDev, leafOrder, perms, oxys, amps, leafParams, nSlots,
                    new java.util.ArrayList<>(), new java.util.ArrayList<>(), fillerOrder, fp32);
        }

        // [DELTA] (2026-10-26) ORDEN ORIGINAL, A PROPOSITO: `%SPLINE_BASE%` TIENE que sustituirse
        // DESPUES de insertar `__SPLINE_HELPERS__` (los helpers llevan ese marcador dentro) y
        // `__FUNCS__` se queda donde estaba. Se probo a mover `__FUNCS__` al final para no
        // recorrer 8 veces los 284 KB ya expandidos: ROMPIO el esqueleto (`rejillaEnDispositivo`
        // devolvia null y `EnsambleGpuTest` caia) porque el `%SPLINE_BASE%` de dentro de los
        // helpers se quedaba sin sustituir => OpenCL invalido. Medido: el reorden ahorraba ~5 ms
        // de 20; no compensa el riesgo. (o_O)
        int kMemo = memoSubs.size();
        // [DELTA] (2026-11-03) La direccion de la memo, por layout. Con cero slots no se declara
        // nada: `mn`/`memo` quedarian sin usuario y `mbase` con K=0 seria basura. (o_-)
        String memoPre;
        if (kMemo == 0) {
            memoPre = "";
        } else if (MEMO_PRIVADA) {
            memoPre = "__private double memo[__MEMO_K__];";
        } else if (MEMO_TRANSPUESTA) {
            memoPre = "__global double *memo = memoBuf + gid;\n"
                    + "                const int mn = n;";
        } else {
            memoPre = "const int mbase = gid * __MEMO_K__;";
        }
        String srcOut = KERNEL_TEMPLATE
                .replace("__FUNCS__", funcsTxt)
                .replace("__BODY__", "")
                .replace("__MEMO_FILL__", memoFill)
                .replace("__MEMO_PRE__", memoPre)
                .replace("__PPH__", String.valueOf(PUNTOS_POR_HILO))
                .replace("__MEMO_K__", String.valueOf(kMemo))
                .replace("__RESULT__", resultExpr)
                .replace("__SPLINE_HELPERS__", helpersSplines())
                .replace("__LEAF_EVAL__", leafEvalBlock(leafParams))
                .replace("%SPLINE_BASE%", String.valueOf(splineBase))
                .replace("__COLFILL_BODY__", colFillBody.toString());
        // Reemplazos globales POST-ensamblado (idempotentes: los nuevos tails ya
        // no contienen el patron original). col_fill es inmune por su param
        // renombrado (leafParamsCol).
        // OJO: hay DOS variantes de llamada - con espacios (fn bodies formateados)
        // y sin espacios (emitCall/raiz). Y las DEFS deben conservar su ')' final.
        // [DELTA] (2026-11-03) Hojas especializadas (ver LEAF_BAKE), ANTES de arreglarFirmas.
        srcOut = especializarHojas(srcOut);
        srcOut = arreglarFirmas(srcOut, nSlots > 0);

        // WG-A: modo FP32 â€” conversion global double->float. Los literales
        // hex-float doubles se convierten implicitamente al asignar (redondeo a
        // float = EXACTAMENTE la semantica del modo). Sin paridad por diseÃ±o.
        srcOut = fp32 ? aplicarFp32(srcOut) : srcOut;
        // [DELTA] (2026-11-03) `restrict` al FINAL (despues de fp32: los tipos ya son los
        // definitivos y el patron no depende de ellos). (o_-)
        srcOut = conRestrict(srcOut);

        LOGGER.info("[W-GPU dfcl] arbol compilado: hojas={} niveles={} funcs={} leafEvalCalls={}"
                        + " ceros={} colSlots={} bake={}",
                leafOrder.size(), levelOffset, funcIdx,
                LEAF_BAKE ? countOccurrences(srcOut, "return normal_core(")
                        + countOccurrences(srcOut, "return perlin_core(")
                        + countOccurrences(srcOut, "return blended_eval(")
                        : countOccurrences(srcOut, "leaf_eval("),
                countOccurrences(srcOut, "return 0.0"), nSlots, LEAF_BAKE);
        // Referencias vivas de inners para diagnostico (los DensityFunction son
        // estables: pertenecen al router compartido).
        java.util.List<DensityFunction> innerDfs = new java.util.ArrayList<>();
        for (String fn : colSlotInnerFns) {
            for (var e : funcCache.entrySet()) {
                if (e.getValue().equals(fn)) {
                    innerDfs.add(e.getKey());
                    break;
                }
            }
        }
        return new Compiled(srcOut, leafOrder, perms, oxys, amps, leafParams, nSlots,
                innerDfs, new java.util.ArrayList<>(colSlotIsFlat), fillerOrder, fp32,
                memoSubs.size());
    }

    /**
     * [DELTA] (2026-10-21) El post-ensamblado de firmas (lo comparten el kernel normal y la
     * funcion de dispositivo): las llamadas y las DEFINICIONES de las funciones llevan el grid
     * de columnas, asi que tienen que crecer JUNTAS (si no: "undeclared identifier").
     *
     * <p>[DELTA] (2026-10-22) <b>SOLO si hay caches de columna</b> ({@code cols}). Sin slots,
     * {@code colScratch}/{@code gBaseX}/{@code gBaseZ}/{@code cellW} no los usa NADIE y viajaban
     * en las 157 firmas del arbol real: **13.800 chars de puro relleno** (medido). El kernel
     * {@code df_eval} conserva sus parametros (la firma del host no cambia: solo las funciones
     * INTERNAS dejan de arrastrarlos).
     */
    private String arreglarFirmas(String src, boolean cols) {
        // [DELTA] (2026-10-22) El sufijo se arma ENTERO y se aplica UNA vez: si se aplicara en
        // cadena, el primer reemplazo rompe los patrones del segundo (las firmas ya no acaban en
        // `leafParams)`).
        // OJO: la DEFINICION lleva tipos (`__global double *memoBuf`) y la LLAMADA solo los
        // nombres (`memoBuf, mbase`). Usar el texto de la definicion en la llamada genera
        // `fn1(..., __global float *memoBuf, const int mbase)` = no compila (medido).
        String defs = "";
        String calls = "";
        if (cols) {
            defs += ", __global const double *colScratch,"
                    + " const int gBaseX, const int gBaseZ, const int cellW";
            calls += ", colScratch, gBaseX, gBaseZ, cellW";
        }
        // [DELTA] (2026-11-03) E4: el scratch de la MEMOIZACION viaja como parametro (una funcion
        // C no ve el array del kernel). El layout decide QUE viaja: el buffer y el `mbase`
        // (franja), el puntero desplazado al work-item y el paso de fila `mn` (transpuesta), o el
        // array privado del hilo (privada). Ver MEMO_LAYOUT. (^o^)
        if (!memoSubs.isEmpty()) {
            defs += defsMemo();
            calls += ", " + argsMemo();
        }
        if (defs.isEmpty()) {
            return src;
        }
        return extender(src, defs, calls);
    }

    /** [DELTA] Anade el parametro a TODAS las firmas (con tipos) y llamadas (solo nombres). */
    private static String extender(String src, String defs, String calls) {
        String out = src.replace(", allPerms, allOxys, allAmps, leafParams)",
                ", allPerms, allOxys, allAmps, leafParams" + calls + ")");
        out = out.replace(",allPerms,allOxys,allAmps,leafParams)",
                ",allPerms,allOxys,allAmps,leafParams" + calls + ")");
        out = out.replace("__global const double *leafParams)",
                "__global const double *leafParams" + defs + ")");
        out = out.replace("__global const double* leafParams)",
                "__global const double* leafParams" + defs + ")");
        return out;
    }

    private int levelCount(PerlinNoise noise) throws Exception {
        Object arrObj = fPNLevels.get(noise);
        return java.lang.reflect.Array.getLength(arrObj);
    }

    private double lowInOf(PerlinNoise noise) throws Exception {
        return (double) fPLowIn.get(noise);
    }

    private double lowValOf(PerlinNoise noise) throws Exception {
        return (double) fPLowVal.get(noise);
    }

    private static byte[] concatBytes(List<byte[]> list) {
        int total = list.stream().mapToInt(b -> b.length).sum();
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] b : list) {
            System.arraycopy(b, 0, out, pos, b.length);
            pos += b.length;
        }
        return out;
    }

    private static double[] concatDoubles(List<double[]> list) {
        int total = list.stream().mapToInt(d -> d.length).sum();
        double[] out = new double[total];
        int pos = 0;
        for (double[] d : list) {
            System.arraycopy(d, 0, out, pos, d.length);
            pos += d.length;
        }
        return out;
    }

    private static int countOccurrences(String hay, String needle) {
        int n = 0, idx = 0;
        while ((idx = hay.indexOf(needle, idx)) >= 0) {
            n++;
            idx += needle.length();
        }
        return n;
    }

    /** Contexto FunctionContext para tests/referencia Java. */
    public static DensityFunction.FunctionContext contextAt(int x, int y, int z) {
        return new DensityFunction.FunctionContext() {
            @Override
            public int blockX() {
                return x;
            }

            @Override
            public int blockY() {
                return y;
            }

            @Override
            public int blockZ() {
                return z;
            }
        };
    }

    // __FUNCS__ = funciones df/spline; __RESULT__ = expresion final del root.
    //
    // [DELTA] (2026-10-21) MODO SLOTS (la medula del coral): el kernel que interpola el
    // lattice por bloque. Un bloque = un work-item; las 8 esquinas se LEEN del lattice (no se
    // evalua el ruido: ya lo calculo la GPU) y el algebra del lerp3 es el de vanilla.
    /**
     * [DELTA] (2026-10-21) La conversion a fp32 del programa (la de "WG-A", reutilizada).
     *
     * <p>Conversion textual global {@code double} -&gt; {@code float} + el sufijo {@code f} en los
     * literales flotantes (sin sufijo son double en CL y las llamadas a los builtins sobrecargados
     * darian "ambiguous call"). Los literales hex-float se convierten implicitamente al asignar
     * (el redondeo a float es exactamente la semantica del modo).
     *
     * <p>POR QUE ESTA EN UN METODO: el modo SLOTS (la medula del coral) ensambla SU programa
     * aparte (header + funciones + kernel upsample) => antes se le escapaba la conversion y la
     * medula salia en fp64 mientras el resto del camino GPU era fp32 (mezclar precisiones en la
     * MISMA magnitud es la forma mas sutil de romper la paridad).
     */
    private static String aplicarFp32SiCorresponde(String src) {
        if (!FP32) {
            return src;
        }
        String out = src.replace("double", "float");
        out = out.replaceAll("(0x[0-9a-fA-F]+\\.[0-9a-fA-F]*p[+-]?[0-9]+)(?![fF\\w])", "$1f");
        out = out.replaceAll("((?<![\\w.])-?\\d+\\.\\d+(?:[eE][+-]?\\d+)?)(?![fF\\w])", "$1f");
        return out;
    }

    /**
     * [DELTA] (2026-10-21) La conversion a fp32 INCONDICIONAL (la del coral, por regla).
     *
     * <p>Conversion textual global {@code double} -&gt; {@code float} + el sufijo {@code f} en los
     * literales flotantes (sin sufijo son double en CL y las llamadas a los builtins sobrecargados
     * darian "ambiguous call"). Los literales hex-float se convierten implicitamente al asignar
     * (el redondeo a float es exactamente la semantica del modo).
     */
    private static String aplicarFp32(String src) {
        String out = src.replace("double", "float");
        out = out.replaceAll("(0x[0-9a-fA-F]+\\.[0-9a-fA-F]*p[+-]?[0-9]+)(?![fF\\w])", "$1f");
        out = out.replaceAll("((?<![\\w.])-?\\d+\\.\\d+(?:[eE][+-]?\\d+)?)(?![fF\\w])", "$1f");
        return out;
    }

    /**
     * [DELTA] (2026-10-21) El flag de precision del CORAL (decision del General: fp32 total =>
     * "el terreno es del coral").
     *
     * <p>El coral es un motor NUEVO (el terreno es suyo), asi que su precision es suya: no
     * comparte el flag del camino viejo ({@code organellium.gpu.fp32}, que era "WG-A: terreno
     * propio" con otra semantica). Con fp32:
     * <ul>
     *   <li>la medula, la corona y la monda trabajan en float;</li>
     *   <li>el lattice conserva valores con precision de float (el kernel los calcula en float;
     *       el transporte sigue en double[] y se puede pasar a float[] aparte: no es el cuello);</li>
     *   <li>el terreno NO es bit-exacto con vanilla (por diseno: es el terreno del coral), pero
     *       es DETERMINISTA (las operaciones float son IEEE estrictas: la misma GPU da siempre el
     *       mismo mundo).</li>
     * </ul>
     */
    public static final boolean CORAL_FP32 =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.fp32", "true"));

    private static final String UPSAMPLE_KERNEL = """
            __kernel void upsample(__global const double *lat,
                                   __global const uchar *allPerms,
                                   __global const double *allOxys,
                                   __global const double *allAmps,
                                   __global const double *leafParams,
                                   const int firstX,
                                   const int firstY,
                                   const int firstZ,
                                   const int blocksX,
                                   const int blocksY,
                                   const int blocksZ,
                                   __global double *out,
                                   const int n) {
                // [DELTA] (2026-10-26) DISPATCH 3D: (x,y,z) sale de los ids. Antes era 1D y
                // reconstruia la posicion con `gid % blocksX` y dos `/` — y el divisor es un
                // ARGUMENTO (no constante), asi que en GPU son ~20-40 ciclos cada uno y NO se
                // pueden plegar: 3 modulos + 2 divisiones por work-item en 1,57 M work-items.
                // `gid` se reconstruye para indexar `out` (MISMO orden que antes: x + bx*(y + by*z)).
                int gx = get_global_id(0);
                int gy = get_global_id(1);
                int gz = get_global_id(2);
                int gid = gx + blocksX * (gy + blocksY * gz);
                if (gid >= n) return;
                int ix = firstX + gx;
                int iy = firstY + gy;
                int iz = firstZ + gz;
                out[gid] = __RESULT__;
            }
            """;

    private static final String KERNEL_TEMPLATE = """
            #pragma OPENCL FP_CONTRACT OFF

            __constant int GRAD[16][3] = {
                {1,1,0},{-1,1,0},{1,-1,0},{-1,-1,0},
                {1,0,1},{-1,0,1},{1,0,-1},{-1,0,-1},
                {0,1,1},{0,-1,1},{0,1,-1},{0,-1,-1},
                {1,1,0},{0,-1,1},{-1,1,0},{0,-1,-1}
            };

            static int mth_floor(double v) {
                int i = (int)v;
                return v < (double)i ? i - 1 : i;
            }
            static double mth_lerp(double delta, double start, double end) {
                return start + delta * (end - start);
            }
            static double mth_smoothstep(double t) {
                return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
            }
            static double grad_dot(int gidx, double x, double y, double z) {
                __constant int *g = GRAD[gidx & 15];
                return (double)g[0] * x + (double)g[1] * y + (double)g[2] * z;
            }
            static double perlin_wrap(double v) {
                double f = floor(v / 33554432.0 + 0.5);
                return v - f * 33554432.0;
            }
            static double improved_full(__global const uchar *perm,
                                        double xo, double yo, double zo,
                                        double px, double py, double pz,
                                        double yScale, double yMax) {
                double d0 = px + xo;
                double d1 = py + yo;
                double d2 = pz + zo;
                int xi = mth_floor(d0);
                int yi = mth_floor(d1);
                int zi = mth_floor(d2);
                double dx = d0 - (double)xi;
                double dy = d1 - (double)yi;
                double dz = d2 - (double)zi;
                double dsub = 0.0;
                if (yScale != 0.0) {
                    double d7 = (yMax >= 0.0 && yMax < dy) ? yMax : dy;
                    dsub = (double)mth_floor(d7 / yScale + (double)1.0e-7f) * yScale;
                }
                int pi = perm[xi & 0xFF];
                int pj = perm[(xi + 1) & 0xFF];
                int pk = perm[(pi + yi) & 0xFF];
                int pl = perm[(pi + yi + 1) & 0xFF];
                int pi1 = perm[(pj + yi) & 0xFF];
                int pj1 = perm[(pj + yi + 1) & 0xFF];
                double g00 = grad_dot(perm[(pk + zi) & 0xFF], dx, dy - dsub, dz);
                double g10 = grad_dot(perm[(pi1 + zi) & 0xFF], dx - 1.0, dy - dsub, dz);
                double g01 = grad_dot(perm[(pl + zi) & 0xFF], dx, dy - dsub - 1.0, dz);
                double g11 = grad_dot(perm[(pj1 + zi) & 0xFF], dx - 1.0, dy - dsub - 1.0, dz);
                double g001 = grad_dot(perm[(pk + zi + 1) & 0xFF], dx, dy - dsub, dz - 1.0);
                double g101 = grad_dot(perm[(pi1 + zi + 1) & 0xFF], dx - 1.0, dy - dsub, dz - 1.0);
                double g011 = grad_dot(perm[(pl + zi + 1) & 0xFF], dx, dy - dsub - 1.0, dz - 1.0);
                double g111 = grad_dot(perm[(pj1 + zi + 1) & 0xFF], dx - 1.0, dy - dsub - 1.0, dz - 1.0);
                double sx = mth_smoothstep(dx);
                double sy = mth_smoothstep(dy);
                double sz = mth_smoothstep(dz);
                double z0 = mth_lerp(sy, mth_lerp(sx, g00, g10), mth_lerp(sx, g01, g11));
                double z1 = mth_lerp(sy, mth_lerp(sx, g001, g101), mth_lerp(sx, g011, g111));
                return mth_lerp(sz, z0, z1);
            }
            static double improved_sample(__global const uchar *perm,
                                          double xo, double yo, double zo,
                                          double px, double py, double pz) {
                return improved_full(perm, xo, yo, zo, px, py, pz, 0.0, 0.0);
            }
static double perlin_core(__global const uchar *permBase,
                                      __global const double *oxyBase,
                                      __global const double *ampBase,
                                      int numLevels,
                                      double lowIn, double lowVal,
                                      double x, double y, double z) {
                double acc = 0.0;
                double inf = lowIn;
                double vlf = lowVal;
                for (int i = 0; i < numLevels; ++i) {
                    if (ampBase[i] != 0.0) {
                        __global const uchar *perm = permBase + (long)i * 256;
                        double val = improved_sample(perm,
                                oxyBase[i * 3 + 0], oxyBase[i * 3 + 1], oxyBase[i * 3 + 2],
                                perlin_wrap(x * inf), perlin_wrap(y * inf), perlin_wrap(z * inf));
                        acc += ampBase[i] * val * vlf;
                    }
                    inf *= 2.0;
                    vlf /= 2.0;
                }
                return acc;
            }
            static double normal_core(__global const uchar *allPerms,
                                      __global const double *allOxys,
                                      __global const double *allAmps,
                                      int off, int nl,
                                      double lowIn, double lowVal, double vf,
                                      double x, double y, double z) {
                double a = perlin_core(allPerms + (long)off * 256, allOxys + (long)off * 3,
                                       allAmps + off, nl, lowIn, lowVal, x, y, z);
                double b = perlin_core(allPerms + (long)(off + nl) * 256, allOxys + (long)(off + nl) * 3,
                                       allAmps + off + nl, nl, lowIn, lowVal,
                                       x * 1.0181268882175227, y * 1.0181268882175227, z * 1.0181268882175227);
                return (a + b) * vf;
            }
            static double blended_stack(__global const uchar *allPerms,
                                        __global const double *allOxys,
                                        __global const double *allAmps,
                                        int off, int nl, int jmax,
                                        double sx, double sy, double sz,
                                        double yScaleBase, double yMaxBase) {
                double acc = 0.0;
                double d11 = 1.0;
                for (int j = 0; j < jmax; ++j) {
                    int li = nl - 1 - j;
                    if (li >= 0 && allAmps[off + li] != 0.0) {
                        __global const uchar *perm = allPerms + (long)(off + li) * 256;
                        double val = improved_full(perm,
                                allOxys[(off + li) * 3], allOxys[(off + li) * 3 + 1], allOxys[(off + li) * 3 + 2],
                                perlin_wrap(sx * d11), perlin_wrap(sy * d11), perlin_wrap(sz * d11),
                                yScaleBase * d11, yMaxBase * d11);
                        acc += val / d11;
                    }
                    d11 /= 2.0;
                }
                return acc;
            }
            static double blended_eval(int li, double X, double Y, double Z,
                                       __global const uchar *allPerms,
                                       __global const double *allOxys,
                                       __global const double *allAmps,
                                       __global const double *leafParams) {
                int b = li * 16;
                int offM = (int)leafParams[b + 1];
                int nlM = (int)leafParams[b + 2];
                int nlMin = (int)leafParams[b + 3];
                int nlX = (int)leafParams[b + 4];
                double xzM = leafParams[b + 7];
                double yM = leafParams[b + 8];
                double xzF = leafParams[b + 9];
                double yF = leafParams[b + 10];
                double smear = leafParams[b + 11];
                double d0 = X * xzM;
                double d1 = Y * yM;
                double d2 = Z * xzM;
                double d3 = d0 / xzF;
                double d4 = d1 / yF;
                double d5 = d2 / xzF;
                double d6 = yM * smear;
                double d7 = d6 / yF;
                double d10 = blended_stack(allPerms, allOxys, allAmps,
                        offM, nlM, 8, d3, d4, d5, d7, d4);
                double d16 = (d10 / 10.0 + 1.0) / 2.0;
                double d8 = 0.0;
                double d9 = 0.0;
                if (!(d16 >= 1.0)) {
                    d8 = blended_stack(allPerms, allOxys, allAmps,
                            offM + nlM, nlMin, 16, d0, d1, d2, d6, d1);
                }
                if (!(d16 <= 0.0)) {
                    d9 = blended_stack(allPerms, allOxys, allAmps,
                            offM + nlM + nlMin, nlX, 16, d0, d1, d2, d6, d1);
                }
                double dd = d16 < 0.0 ? 0.0 : (d16 > 1.0 ? 1.0 : d16);
                double s0 = d8 / 512.0;
                double s1 = d9 / 512.0;
                return (s0 + dd * (s1 - s0)) / 128.0;
            }
            __LEAF_EVAL__

            static double col_read(__global const double *colScratch, int slot,
                                   int cx, int cz, int gBaseX, int gBaseZ, int cellW) {
                int colX = (cx - gBaseX) / cellW;
                int colZ = (cz - gBaseZ) / cellW;
                return colScratch[slot * 25 + colZ * 5 + colX];
            }

            __SPLINE_HELPERS__

            __FUNCS__

            __kernel void col_fill(__global double *colScratch,
                                   __global const int *meta,
                                   __global const uchar *allPerms,
                                   __global const double *allOxys,
                                   __global const double *allAmps,
                                   __global const double *leafParamsCol) {
                int gid = get_global_id(0);
                if (gid >= 25) return;
                int gBaseX = meta[0];
                int gBaseZ = meta[1];
                int cellW = meta[2];
                int cyCol = meta[3];
                int bx = gBaseX + (gid % 5) * cellW;
                int bz = gBaseZ + (gid / 5) * cellW;
                __COLFILL_BODY__
            }

            __kernel void df_eval(__global const int *ixs,
                                  __global const int *iys,
                                  __global const int *izs,
                                  __global const uchar *allPerms,
                                  __global const double *allOxys,
                                  __global const double *allAmps,
                                  __global const double *leafParams,
                                  __global const double *colScratch,
                                  const int gBaseX,
                                  const int gBaseZ,
                                  const int cellW,
                                  __global double *out,
                                  const int n,
                                  __global double *memoBuf) {
                // [DELTA] (2026-11-03) T5: EL BUCLE POR WORK-ITEM, DE VERDAD.
                // POR QUE: `organellium.gpu.puntosPorHilo` YA dividia la rejilla por K
                // (`workItems(n)`) pero el kernel NO tenia bucle y `definePuntos()` no lo llamaba
                // nadie: con K>1 solo se calculaban n/K puntos y el resto del readback era basura,
                // EN SILENCIO (el default 1 lo escondia, landmine 89). El bucle hace que la
                // rejilla y el kernel digan lo mismo. `PUNTOS_POR_HILO` viene de la MISMA
                // propiedad del sistema en los dos sitios (`OrganelliumGpuDfKernels` para la
                // rejilla, este compilador para el literal). (x_x)
                const int kPorHilo = __PPH__;
                const int gid0 = (int)get_global_id(0) * kPorHilo;
                for (int punto = 0; punto < kPorHilo; punto++) {
                    int gid = gid0 + punto;
                    if (gid >= n) return;
                    int ix = ixs[gid];
                    int iy = iys[gid];
                    int iz = izs[gid];
                    // [DELTA] (2026-11-03) E4: la memo por punto vive en `memoBuf` (una funcion C
                    // no ve el array del kernel y el tamano local lo elige el driver => __local no
                    // vale). Abajo se la direcciona: transpuesta o por franja (ver MEMO_LAYOUT).
                    __MEMO_PRE__

                    __MEMO_FILL__
                    out[gid] = __RESULT__;
                }
            }
            """;
}
