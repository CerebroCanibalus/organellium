// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;

import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * [DELTA] C4: LAS REGLAS DE SUPERFICIE (el coral): la hierba, la tierra, la arena, la grava y el
 * deepslate. Es lo que convierte el "todo es piedra" de la monda en el terreno que se ve.
 *
 * <p>QUE HACE: copia el ALGORITMO de vanilla ({@code SurfaceSystem.buildSurface} +
 * {@code SurfaceRules}) y lo parte en dos:
 * <ul>
 *   <li>la <b>CPU</b> arma las tablas POR COLUMNA (la profundidad de la superficie con su
 *       aleatorio posicional, el ruido secundario, el nivel minimo de superficie, el bioma y la
 *       temperatura): son decisiones discretas y memoizables, igual que los centros del riñon;</li>
 *   <li>la <b>GPU</b> corre el <b>arbol de reglas</b> (compilado a OpenCL) dentro de la
 *       <b>maquina de estados por columna</b> de vanilla: {@code stoneDepthAbove},
 *       {@code stoneDepthBelow} y {@code waterHeight} se cuentan bajando por la columna.</li>
 * </ul>
 *
 * <p><b>POR QUE LA MAQUINA DE ESTADOS ES POR COLUMNA Y NO POR BLOQUE</b>: las condiciones de
 * vanilla no dependen del bloque aislado: {@code stone_depth} cuenta cuantos bloques solidos hay
 * por encima ({@code stoneDepthAbove}) y cuantos por debajo ({@code stoneDepthBelow}),
 * {@code water} necesita la altura del agua... Es SECUENCIAL dentro de la columna =&gt; un
 * work-item por columna (4096 por celda), y dentro de ese work-item se baja de arriba a abajo.
 *
 * <p><b>LOS TIPOS DE VANILLA NO SON PUBLICOS</b> ({@code SurfaceRules$StoneDepthCheck} &amp; cia
 * son package-private) =&gt; hay que espiarlos. Se usa {@link MethodHandle} (la regla del proyecto:
 * AT &gt; evento &gt; mixin &gt; reflexion; el AT esta bloqueado porque el archivo lo tiene el
 * General en curso =&gt; reflexion, y cuando el archivo se libere se cambia a AT: es local).
 *
 * <p><b>LO QUE NO ENTRA (declarado)</b>: {@code bandlands} (las bandas de terracota de las
 * mesetas) no se emite =&gt; en esas biomas la superficie sale con la regla normal (diferencia
 * conocida y localizada), y las extensiones {@code erodedBadlandsExtension} /
 * {@code frozenOceanExtension} de {@code SurfaceSystem} tampoco.
 */
public final class OrganelliumCoralReglas {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** El centinela de vanilla para "no hay agua" ({@code Integer.MIN_VALUE}). */
    public static final int SIN_AGUA = Integer.MIN_VALUE;

    /** Los bits reservados de la mascara por columna. [DELTA] (2026-10-26) FUERA del rango de
     *  biomas: con 24/25 colisionaban con las condiciones de bioma 24 (`jagged_peaks`) y 25
     *  (`grove`), asi que el frio y la pendiente encendian condiciones ajenas. Ahora van al final
     *  del int, y `nodosDeBioma` deduplica para que las condiciones quepan por debajo. (o_O) */
    public static final int BIT_TEMPERATURA = 40;
    public static final int BIT_PENDIENTE = 41;

    /** El centinela de vanilla para "no hay piedra debajo" ({@code WAY_BELOW_MIN_Y}). */
    public static final int MUY_ABAJO = -32512;

    private OrganelliumCoralReglas() {
    }

    /**
     * [DELTA] Las tablas POR COLUMNA de la celda (el indice de columna es {@code x + blocksX*z}).
     */
    public record Tablas(int[] profundidad, float[] secundario, int[] minSuperficie,
                         long[] bits, float[] ruidos, int ruidosPorColumna,
                         // [DELTA] (2026-10-29) V1-b: mascara del bioma VECINO y peso de frontera
                         // por columna. Null cuando la franja esta apagada (default). (o_-)
                         long[] bitsVecino, byte[] peso) {

        /** Constructor sin dither: la franja esta apagada y no hay vecino que mezclar. */
        public Tablas(int[] profundidad, float[] secundario, int[] minSuperficie,
                      long[] bits, float[] ruidos, int ruidosPorColumna) {
            this(profundidad, secundario, minSuperficie, bits, ruidos, ruidosPorColumna, null, null);
        }
    }

    /** [DELTA] El programa compilado del arbol de reglas (la fuente CL + cuantos ruidos usa). */
    public record Programa(String fuente, int ruidosPorColumna, int condicionesDeBioma) {
    }

    // ---- LA MAQUINA DE ESTADOS (vanilla: SurfaceSystem.buildSurface) ----

    /** [DELTA] El preludio: el pseudoaleatorio posicional de vanilla (para vertical_gradient). */
    private static final String PRELUDIO = """
            // vanilla: Mth.getSeed (el hash posicional del arbol)
            static long org_semilla(int x, int y, int z) {
                long l = (long)(int)(x * 3129871) ^ ((long)z * 116129781L) ^ (long)y;
                l = l * l * 42317861L + l * 11L;
                return l >> 16;
            }

            // vanilla: LegacyRandomSource.nextFloat (LCG de 48 bits, 24 bits de salida)
            static float org_siguienteFloat(long semilla) {
                ulong s = ((ulong)semilla ^ 25214903917UL) & 281474976710655UL;
                s = (s * 25214903917UL + 11UL) & 281474976710655UL;
                return (float)((int)(s >> 24)) * 5.9604645E-8f;
            }

            // vanilla: Mth.map
            static float org_map(float v, float inMin, float inMax, float outMin, float outMax) {
                return outMin + (v - inMin) * (outMax - outMin) / (inMax - inMin);
            }
            """;

    /** [DELTA] El kernel de la maquina de estados (una columna por work-item). */
    private static final String KERNEL = """
            // [DELTA] (2026-10-29) V1-b: HASH POSICIONAL DEL DITHER. Tiene que dar EL MISMO numero
            // que OrganelliumBiomas.hash (Java): enteros de 32 bits con desbordamiento, sin long ni
            // coma flotante (las reglas de conversion no son las mismas).
            //
            // OJO CON EL SIGNO: en Java `>>>` es desplazamiento LOGICO. En C, `>>` sobre un `int`
            // con signo es ARITMETICO (mete el bit de signo), asi que con valores negativos da
            // otro numero. Medido: 51 bloques de frontera pintados al reves (grass_block donde iba
            // red_sand). Por eso el calculo va en `uint`, que es 32 bits sin signo en los dos
            // lados y el desplazamiento coincide. (x_x)
            inline int org_hash(int x, int y, int z) {
                uint h = (uint)x * 374761393u + (uint)y * 668265263u + (uint)z * 1274126177u;
                h = (h ^ (h >> 13)) * 1103515245u;
                return (int)(h ^ (h >> 16));
            }

            __kernel void reglas_superficie(__global uchar *bloques,
                                            __global const int *corona,
                                            __global const int *profundidad,
                                            __global const float *secundario,
                                            __global const int *minSuperficie,
                                            __global const long *bits,
                                            __global const float *ruidos,
                                            __global const long *bitsVecino,
                                            __global const uchar *peso,
                                            const int dither,
                                            const int blocksX, const int blocksY, const int blocksZ,
                                            const int bx0, const int by0, const int bz0,
                                            const int idRoca, const int idAgua, const int idLava,
                                            const int idAire, const int ruidosPorCol) {
                int col = get_global_id(0);
                if (col >= blocksX * blocksZ) { return; }
                int x = col % blocksX;
                int z = col / blocksX;
                int top = corona[col] + 2;
                if (top > blocksY - 1) { top = blocksY - 1; }
                int sd = profundidad[col];
                float sec = secundario[col];
                int minsurf = minSuperficie[col];
                long b = bits[col];
                int rbase = col * ruidosPorCol;
                int sda = 0;
                int wh = -2147483648;
                int sdbBase = 2147483647;
                for (int y = top; y >= 0; y--) {
                    int idx = x + blocksX * (y + blocksY * z);
                    int id = bloques[idx];
                    if (id == idAire) {
                        sda = 0;
                        wh = -2147483648;
                    } else if (id == idAgua || id == idLava) {
                        if (wh == -2147483648) { wh = by0 + y + 1; }
                    } else {
                        int wy = by0 + y;
                        if (sdbBase >= wy) {
                            sdbBase = -32512;
                            for (int j = y - 1; j >= -1; j--) {
                                int idb = idAire;
                                if (j >= 0) { idb = bloques[x + blocksX * (j + blocksY * z)]; }
                                if (idb == idAire || idb == idAgua || idb == idLava) {
                                    sdbBase = by0 + j + 1;
                                    break;
                                }
                            }
                        }
                        sda++;
                        int sdb = wy - sdbBase + 1;
                        if (id == idRoca) {
                            // [DELTA] (2026-10-29) V1-b DITHER: la misma regla que aplicarEnCpu.
                            // Dos evaluaciones SOLO con peso y vecino; si el elegido no aplica (-1)
                            // se usa el otro, porque un hueco sin pintar se ve peor que la frontera
                            // dura. (o_-)
                            int nuevo;

                            // [DELTA] (2026-10-29) El ternario NO lee cuando `dither` es 0: en C
                            // solo se evalua la rama tomada. Asi, con la franja apagada (default),
                            // no se toca ni un byte de los buffers del dither, que ni existen.
                            // (x_x)
                            uchar w = dither != 0 ? peso[col] : (uchar)0;
                            long bv = dither != 0 ? bitsVecino[col] : 0L;

                            if (w > 0 && bv != 0) {
                                int propio = __RAIZ__(bx0 + x, wy, bz0 + z, sd, sda, sdb, wh,
                                                     sec, minsurf, b, ruidos, rbase);
                                int otro = __RAIZ__(bx0 + x, wy, bz0 + z, sd, sda, sdb, wh,
                                                   sec, minsurf, bv, ruidos, rbase);
                                int usarOtro = (org_hash(bx0 + x, wy, bz0 + z) & 0xFF) < (int)w;

                                nuevo = usarOtro ? otro : propio;

                                if (nuevo < 0) {
                                    nuevo = usarOtro ? propio : otro;
                                }
                            } else {
                                nuevo = __RAIZ__(bx0 + x, wy, bz0 + z, sd, sda, sdb, wh,
                                                 sec, minsurf, b, ruidos, rbase);
                            }

                            if (nuevo >= 0) { bloques[idx] = (uchar)nuevo; }
                        }
                    }
                }
            }
            """;

    /** Los programas ya construidos (por arbol de reglas: la fuente cambia con el). */
    private static final Map<Object, long[]> PROGRAMAS = new IdentityHashMap<>();

    /**
     * [DELTA] Compila el arbol de reglas a OpenCL (una funcion por nodo; -1 = "no aplica").
     *
     * @param paleta   el id de cada BlockState en la paleta de la celda
     * @param minGenY  el minimo del mundo (para resolver los anclajes de Y)
     * @param genDepth la altura del mundo
     */
    /**
     * [DELTA] (2026-10-26) EL PROGRAMA DE REGLAS SE COMPILA UNA VEZ POR MUNDO, NO POR CELDA.
     *
     * <p>SINTOMA QUE LO DELATO: la diseccion por celda tenia un AGUJERO de 23-46 ms entre
     * `componer` y `tabla` sin campo ninguno (las dos sesiones del lattice discrepaban justo
     * ahi). Al abrirlo era esta llamada, y SUS CUATRO ARGUMENTOS SON CONSTANTES DEL MUNDO
     * (`reglas`, la paleta, `minGenY`, `genDepth`): el mismo arbol reensamblado 146 veces por
     * pregen. Es MAS de lo que ahorra el lattice grueso entero (~25 ms/celda).
     *
     * <p>CLAVE DE CONTENIDO, NO DE IDENTIDAD: `idPorEstado()` devuelve `Map.copyOf(...)` (otro
     * mapa cada llamada) y la paleta CRECE perezosamente al ver estados nuevos. Cacheando por
     * identidad se reutilizaria un programa con IDS OBSOLETOS => terreno roto sin un solo error
     * (la misma familia de bugs que la mascara `int` de biomas). La firma es CONMUTATIVA (XOR)
     * para que el orden de `Map.copyOf` no importe. (o_O)
     *
     * <p>KILL-SWITCH para el A/B honesto: `-Dorganellium.coral.reglas.cache=false`.
     */
    private static final boolean CACHE =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.reglas.cache", "true"));

    /** [DELTA] {reglas, paleta-con-la-que-se-compilo, minGenY, genDepth, Programa}. */
    private static volatile Object[] memo;

    /**
     * [DELTA] La clave es el CONTENIDO EXACTO de la paleta, no un hash. `Map.equals` es
     * content-based (mismo tamaño y mismo valor para toda clave), asi que NO puede colisionar:
     * un programa cacheado con ids obsoletos es corrupcion de terreno SIN error, y eso ya paso
     * con la mascara `int` de biomas. Con ~25 entradas cuesta menos que calcular una firma. (o_O)
     */
    private static boolean memoVale(Object[] m, Object reglas, Map<BlockState, Integer> paleta,
                                    int minGenY, int genDepth) {
        return CACHE && m != null && m[0] == reglas && ((Map<?, ?>) m[1]).equals(paleta)
                && (Integer) m[2] == minGenY && (Integer) m[3] == genDepth;
    }

    public static Programa compilar(Object reglas, Map<BlockState, Integer> paleta,
                                    int minGenY, int genDepth) {
        Object[] m = memo;
        if (memoVale(m, reglas, paleta, minGenY, genDepth)) {
            return (Programa) m[4];
        }
        synchronized (OrganelliumCoralReglas.class) {
            m = memo;
            if (memoVale(m, reglas, paleta, minGenY, genDepth)) {
                return (Programa) m[4];
            }
            Programa p = compilarNuevo(reglas, paleta, minGenY, genDepth);
            // Se guarda el MAPA RECIBIDO (ya es copia inmutable de `idPorEstado`): retiene ~25
            // entradas, y garantiza que la comparacion siguiente es contra lo que se compilo.
            memo = new Object[]{reglas, paleta, minGenY, genDepth, p};
            return p;
        }
    }

    /** [DELTA] El camino de siempre: ensambla el arbol de reglas sin memoria. */
    private static Programa compilarNuevo(Object reglas, Map<BlockState, Integer> paleta,
                                    int minGenY, int genDepth) {
        Emisor e = new Emisor(paleta, minGenY, genDepth);
        // [DELTA] (2026-10-26) EL BIT DE CADA CONDICION DE BIOMA SALE DE **ESTA** LISTA.
        // EL BUG QUE ARREGLA (la arena roja en parches cuadrados): `TablaBiomas` construye la
        // mascara con `1 << i` donde `i` es la POSICION EN `nodosDeBioma(reglas)`, mientras el
        // emisor asignaba el bit con un CONTADOR en el orden en que EMITIA. Dos enumeraciones del
        // mismo arbol: si no coinciden exactamente, los bits salen barajados y una condicion
        // `isBiome(BADLANDS, ERODED_BADLANDS, WOODED_BADLANDS)` puede pasar en un `beach` =>
        // `red_sand` (medido: 464-2748 columnas por celda en biomas forest/plains/beach).
        e.nodosBioma = nodosDeBioma(reglas);
        String raiz = e.regla(reglas);
        StringBuilder src = new StringBuilder(PRELUDIO).append('\n');
        src.append(e.funciones);
        src.append('\n').append(KERNEL.replace("__RAIZ__", raiz));
        // [DELTA] (2026-10-26) VOLCADO DEL ARBOL DE REGLAS COMPILADO. La arena roja sale en
        // `beach`/`forest` y el unico emisor de `red_sand` de vanilla esta dentro de
        // `ifTrue(isBiome(BADLANDS, ERODED_BADLANDS, WOODED_BADLANDS))`. Si el `red_sand` aparece
        // en el fuente generado FUERA de esa puerta, el bug esta en el emisor y se ve leyendo.
        // (o_O)
        String tagReglas = System.getProperty("organellium.dfcl.dump");
        if (tagReglas == null && Boolean.getBoolean("organellium.gpu.profiling")) {
            tagReglas = "juego";
        }
        if (tagReglas != null && !tagReglas.isEmpty()) {
            try {
                // Cabecera con el mapa id -> bloque: el C generado usa IDS de paleta, no nombres,
                // asi que sin esto no se puede saber cual es el `red_sand` en el fuente. (o_O)
                StringBuilder cab = new StringBuilder("// MAPA id -> bloque de la paleta\n");
                paleta.entrySet().stream()
                        .sorted(java.util.Map.Entry.comparingByValue())
                        .forEach(en -> cab.append("// id=").append(en.getValue()).append(" = ")
                                .append(en.getKey().getBlock().toString()).append('\n'));
                // [DELTA] (2026-10-26) QUE BIOMA ES CADA BIT. Es lo que cierra la arena roja: el
                // `red_sand` esta gateado por `((b >> 3) & 1)` y ese bit viene encendido en un
                // `beach`. Aqui se ve a que biomas corresponde el bit 3. (o_O)
                cab.append("// MAPA bit -> condicion de bioma\n");
                for (int i = 0; i < e.nodosBioma.size(); i++) {
                    Object n = e.nodosBioma.get(i);
                    cab.append("// bit=").append(i).append(" nodo=")
                            .append(n.getClass().getSimpleName());
                    try {
                        java.lang.reflect.Field fb = n.getClass().getDeclaredField("biomes");
                        fb.setAccessible(true);
                        cab.append(" biomas=").append(fb.get(n));
                    } catch (Throwable ignored) {
                        // si no se puede leer, se deja sin detalle
                    }
                    cab.append('\n');
                }
                cab.append('\n');
                java.nio.file.Path p = java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"), "reglas_" + tagReglas + ".cl");
                java.nio.file.Files.writeString(p, cab + src.toString());
                LOGGER.info("[W-GPU reglas] arbol de reglas volcado a {} ({} chars)",
                        p, src.length());
            } catch (Throwable t) {
                LOGGER.warn("[W-GPU reglas] volcado fallo: {}", t.toString());
            }
        }
        return new Programa(src.toString(), e.ruidos, e.biomas);
    }

    /**
     * [DELTA] Aplica las reglas a la celda EN LA GPU. {@code bloques} entra con la base de la
     * monda + el riñon (los ids de la paleta: aire / roca / agua / lava) y sale con los ids
     * finales.
     *
     * @param corona la altura del bloque MAS ALTO NO AIRE por columna (el agua cuenta: es el
     *               {@code WORLD_SURFACE_WG} de vanilla, NO la superficie solida)
     */
    public static void aplicar(OrganelliumGpuDevice dev, Programa prog, Tablas t,
                               byte[] bloques, int[] corona,
                               int blocksX, int blocksY, int blocksZ,
                               int bx0, int by0, int bz0,
                               int idRoca, int idAgua, int idLava, int idAire) {
        long ctx = dev.context();
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long bufBloques = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_WRITE | (long) CL10.CL_MEM_COPY_HOST_PTR,
                bytes(bloques), err);
        long bufCorona = ints(ctx, corona, err);
        if (bufBloques == 0 || bufCorona == 0 || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(reglas) fallo (err=" + err.get(0) + ")");
        }
        aplicarEn(dev, prog, t, bufBloques, bufCorona, blocksX, blocksY, blocksZ, bx0, by0, bz0,
                idRoca, idAgua, idLava, idAire);
        ByteBuffer leido = BufferUtils.createByteBuffer(bloques.length);
        CL10.clEnqueueReadBuffer(dev.queue(), bufBloques, true, 0L, leido, null, null);
        leido.get(bloques);
        CL10.clReleaseMemObject(bufBloques);
        CL10.clReleaseMemObject(bufCorona);
    }

    /**
     * [DELTA] (2026-10-23) LAS REGLAS CON LOS BUFFERS DEL LLAMADOR: los ids y la corona YA estan en
     * la VRAM (se modifican in situ) y no se leen aqui.
     *
     * <p>POR QUE: la cadena vieja subia 1,57 MB de ids + los leia de vuelta SOLO para escribirlos
     * con `set` por bloque en la CPU. Ahora el id final se queda en la GPU y sale ya EMPAQUETADO
     * por seccion ({@link OrganelliumCoralGpu#empaquetar}).
     */
    public static void aplicarEn(OrganelliumGpuDevice dev, Programa prog, Tablas t,
                                 long bufBloques, long bufCorona,
                                 int blocksX, int blocksY, int blocksZ,
                                 int bx0, int by0, int bz0,
                                 int idRoca, int idAgua, int idLava, int idAire) {
        long ctx = dev.context();
        IntBuffer err = BufferUtils.createIntBuffer(1);
        int n = blocksX * blocksZ;

        long bufProf = ints(ctx, t.profundidad(), err);
        long bufSec = floats(ctx, t.secundario(), err);
        long bufMin = ints(ctx, t.minSuperficie(), err);
        long bufBits = longs(ctx, t.bits(), err);
        long bufRuidos = floats(ctx, t.ruidos(), err);
        if (bufProf == 0 || bufSec == 0 || bufMin == 0 || bufBits == 0 || bufRuidos == 0
                || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(reglas) fallo (err=" + err.get(0) + ")");
        }
        // [DELTA] (2026-10-29) V1-b: los dos buffers del dither. Con la franja APAGADA (default)
        // no se crean: se pasa NULL, que es legal para un puntero de kernel siempre que no se
        // desreferencie, y el kernel no lo hace porque su `dither` vale 0. Asi la mejora no
        // cuesta ni una reserva cuando esta apagada. (o_-)
        boolean conDither = OrganelliumBiomas.dither() && t.bitsVecino() != null
                && t.peso() != null;
        long bufBitsVecino = conDither ? longs(ctx, t.bitsVecino(), err) : 0L;
        long bufPeso = conDither ? bytesBuf(ctx, t.peso()) : 0L;
        try {
            aplicarEnBufs(dev, prog, bufProf, bufSec, bufMin, bufBits, bufRuidos,
                    bufBitsVecino, bufPeso, conDither ? 1 : 0,
                    bufBloques, bufCorona, blocksX, blocksY, blocksZ, bx0, by0, bz0,
                    idRoca, idAgua, idLava, idAire, Math.max(1, t.ruidosPorColumna()));
        } finally {
            CL10.clReleaseMemObject(bufProf);
            CL10.clReleaseMemObject(bufSec);
            CL10.clReleaseMemObject(bufMin);
            CL10.clReleaseMemObject(bufBits);
            CL10.clReleaseMemObject(bufRuidos);

            if (bufBitsVecino != 0L) {
                CL10.clReleaseMemObject(bufBitsVecino);
            }

            if (bufPeso != 0L) {
                CL10.clReleaseMemObject(bufPeso);
            }
        }
    }

    /**
     * [DELTA] (2026-10-26) B1: el nucleo de aplicar (args + enqueue + finish). Lo comparten
     * `aplicarEn` (que sube las tablas del host) y `aplicarEnDispositivo` (que las trae
     * puestas de `tablasEn`). Mismos args, mismo kernel, mismo orden que siempre.
     */
    static void aplicarEnBufs(OrganelliumGpuDevice dev, Programa prog,
                              long bufProf, long bufSec, long bufMin, long bufBits,
                              long bufRuidos,
                              long bufBitsVecino, long bufPeso, int dither,
                              long bufBloques, long bufCorona,
                              int blocksX, int blocksY, int blocksZ,
                              int bx0, int by0, int bz0,
                              int idRoca, int idAgua, int idLava, int idAire,
                              int ruidosPorColumna) {
        long[] pk = programaDe(dev, prog);
        long kern = pk[1];
        int a = 0;
        CL10.clSetKernelArg1p(kern, a++, bufBloques);
        CL10.clSetKernelArg1p(kern, a++, bufCorona);
        CL10.clSetKernelArg1p(kern, a++, bufProf);
        CL10.clSetKernelArg1p(kern, a++, bufSec);
        CL10.clSetKernelArg1p(kern, a++, bufMin);
        CL10.clSetKernelArg1p(kern, a++, bufBits);
        CL10.clSetKernelArg1p(kern, a++, bufRuidos);
        // [DELTA] (2026-10-29) V1-b: el ORDEN manda. Estos dos van justo despues de `ruidos`
        // porque asi los declara la firma del kernel; si se cuelan en otro sitio, OpenCL no se
        // queja y el kernel lee basura. (x_x)
        CL10.clSetKernelArg1p(kern, a++, bufBitsVecino);
        CL10.clSetKernelArg1p(kern, a++, bufPeso);
        CL10.clSetKernelArg1i(kern, a++, dither);
        CL10.clSetKernelArg1i(kern, a++, blocksX);
        CL10.clSetKernelArg1i(kern, a++, blocksY);
        CL10.clSetKernelArg1i(kern, a++, blocksZ);
        CL10.clSetKernelArg1i(kern, a++, bx0);
        CL10.clSetKernelArg1i(kern, a++, by0);
        CL10.clSetKernelArg1i(kern, a++, bz0);
        CL10.clSetKernelArg1i(kern, a++, idRoca);
        CL10.clSetKernelArg1i(kern, a++, idAgua);
        CL10.clSetKernelArg1i(kern, a++, idLava);
        CL10.clSetKernelArg1i(kern, a++, idAire);
        CL10.clSetKernelArg1i(kern, a++, Math.max(1, ruidosPorColumna));

        dispatch(dev, kern, blocksX * blocksZ);
    }

    /**
     * [DELTA] (2026-10-26) B1-FASE 1: aplicar reglas con las tablas YA en el device (las
     * produce `tablasEn`). Mismo kernel y args que `aplicarEn`. El llamador libera las 5
     * tablas tras el finish (igual que `aplicarEn` libera las suyas).
     */
    static void aplicarEnDispositivo(OrganelliumGpuDevice dev, Programa prog,
                                     long bufProf, long bufSec, long bufMin, long bufBits,
                                     long bufRuidos,
                                     long bufBloques, long bufCorona,
                                     int blocksX, int blocksY, int blocksZ,
                                     int bx0, int by0, int bz0,
                                     int idRoca, int idAgua, int idLava, int idAire,
                                     int ruidosPorColumna) {
        aplicarEnBufs(dev, prog, bufProf, bufSec, bufMin, bufBits, bufRuidos,
                // [DELTA] (2026-10-29) V1-b: el camino residente NO lleva el dither (sus tablas
                // se suben una vez y no tienen vecino). Se pasa NULL y `dither=0`, y el que
                // elige camino (OrganelliumCoralCuadro) fuerza el de host cuando la franja esta
                // encendida. UN camino solo: dos caminos con distinto resultado es como aparecio
                // la divergencia de 16.384 bloques de los oceanos. (x_x)
                0L, 0L, 0,
                bufBloques, bufCorona, blocksX, blocksY, blocksZ, bx0, by0, bz0,
                idRoca, idAgua, idLava, idAire, ruidosPorColumna);
    }

    // ---- EL EMISOR (el arbol de reglas a OpenCL) ----

    private static final class Emisor {
        private final Map<BlockState, Integer> paleta;
        private final int minGenY;
        private final int genDepth;
        private final StringBuilder funciones = new StringBuilder();
        private final Map<Object, String> cache = new IdentityHashMap<>();
        private int contador;
        private int ruidos;
        private int biomas;

    /** [DELTA] (2026-10-26) Los nodos de bioma en el MISMO orden que usa `TablaBiomas`. */
    java.util.List<Object> nodosBioma = java.util.List.of();

        Emisor(Map<BlockState, Integer> paleta, int minGenY, int genDepth) {
            this.paleta = paleta;
            this.minGenY = minGenY;
            this.genDepth = genDepth;
        }

        /** [DELTA] El literal float de CL (los umbrales de vanilla pueden caer fuera del float). */
        private static String lit(double v) {
            float f = (float) v;
            if (Float.isNaN(f)) {
                return "NAN";
            }
            if (Float.isInfinite(f)) {
                return f > 0 ? "INFINITY" : "-INFINITY";
            }
            return Float.toString(f) + "f";
        }

        private static final String FIRMA = "(int x, int y, int z, int sd, int sda, int sdb, int wh,"
                + " float sec, int minsurf, long b, __global const float *ruidos, int rbase)";

        private static final String ARGS = "(x, y, z, sd, sda, sdb, wh, sec, minsurf, b, ruidos, rbase)";

        /** [DELTA] El nombre de la funcion de un nodo de REGLA (devuelve el id o -1). */
        String regla(Object nodo) {
            if (nodo == null) {
                return constantRule(-1);
            }
            String ya = cache.get(nodo);
            if (ya != null) {
                return ya;
            }
            String tipo = nodo.getClass().getSimpleName();
            String nombre = "r" + (contador++);
            cache.put(nodo, nombre);
            StringBuilder cuerpo = new StringBuilder();
            cuerpo.append("static int ").append(nombre).append(FIRMA).append(" {\n");
            switch (tipo) {
                case "SequenceRuleSource" -> {
                    List<?> hijos = (List<?>) Ref.llamar(nodo, "sequence");
                    for (Object hijo : hijos) {
                        cuerpo.append("    { int r = ").append(regla(hijo)).append(ARGS)
                                .append("; if (r >= 0) { return r; } }\n");
                    }
                    cuerpo.append("    return -1;\n");
                }
                case "TestRuleSource" -> {
                    String cond = condicion(Ref.llamar(nodo, "ifTrue"));
                    String hijo = regla(Ref.llamar(nodo, "thenRun"));
                    cuerpo.append("    if (!").append(cond).append(ARGS)
                            .append(") { return -1; }\n");
                    cuerpo.append("    return ").append(hijo).append(ARGS).append(";\n");
                }
                case "BlockRuleSource" -> {
                    Object estado = Ref.llamar(nodo, "resultState");
                    Integer id = paleta.get(estado);
                    if (id == null) {
                        LOGGER.warn("[W-GPU reglas] el bloque {} no esta en la paleta: se ignora",
                                estado);
                        cuerpo.append("    return -1;\n");
                    } else {
                        cuerpo.append("    return ").append(id).append(";\n");
                    }
                }
                case "Bandlands" -> {
                    LOGGER.warn("[W-GPU reglas] bandlands no soportado (declarado): las mesetas "
                            + "usan la regla normal");
                    cuerpo.append("    return -1;\n");
                }
                default -> {
                    LOGGER.warn("[W-GPU reglas] regla desconocida: {}", tipo);
                    cuerpo.append("    return -1;\n");
                }
            }
            cuerpo.append("}\n\n");
            funciones.append(cuerpo);
            return nombre;
        }

        private String constantRule(int id) {
            String nombre = "r" + (contador++);
            funciones.append("static int ").append(nombre).append(FIRMA)
                    .append(" { return ").append(id).append("; }\n\n");
            return nombre;
        }

        /** [DELTA] El nombre de la funcion de un nodo de CONDICION (devuelve 0/1). */
        String condicion(Object nodo) {
            if (nodo == null) {
                return constantCond(0);
            }
            String ya = cache.get(nodo);
            if (ya != null) {
                return ya;
            }
            String tipo = nodo.getClass().getSimpleName();
            String nombre = "c" + (contador++);
            cache.put(nodo, nombre);
            StringBuilder c = new StringBuilder();
            c.append("static int ").append(nombre).append(FIRMA).append(" {\n");
            switch (tipo) {
                case "StoneDepthCheck" -> {
                    int offset = (int) Ref.llamar(nodo, "offset");
                    boolean addSd = (boolean) Ref.llamar(nodo, "addSurfaceDepth");
                    int rango = (int) Ref.llamar(nodo, "secondaryDepthRange");
                    Object superficie = Ref.llamar(nodo, "surfaceType");
                    boolean techo = "CEILING".equals(String.valueOf(superficie));
                    c.append("    int i = ").append(techo ? "sdb" : "sda").append(";\n");
                    c.append("    int j = ").append(addSd ? "sd" : "0").append(";\n");
                    if (rango == 0) {
                        c.append("    int k = 0;\n");
                    } else {
                        c.append("    int k = (int)org_map(sec, -1.0f, 1.0f, 0.0f, ")
                                .append(lit(rango)).append(");\n");
                    }
                    c.append("    return (i <= 1 + ").append(offset).append(" + j + k) ? 1 : 0;\n");
                }
                case "YConditionSource" -> {
                    Object ancla = Ref.llamar(nodo, "anchor");
                    int multiplicador = (int) Ref.llamar(nodo, "surfaceDepthMultiplier");
                    boolean addSd = (boolean) Ref.llamar(nodo, "addStoneDepth");
                    c.append("    return (y + ").append(addSd ? "sda" : "0")
                            .append(" >= ").append(anclaY(ancla))
                            .append(" + sd * ").append(multiplicador).append(") ? 1 : 0;\n");
                }
                case "WaterConditionSource" -> {
                    int offset = (int) Ref.llamar(nodo, "offset");
                    int multiplicador = (int) Ref.llamar(nodo, "surfaceDepthMultiplier");
                    boolean addSd = (boolean) Ref.llamar(nodo, "addStoneDepth");
                    c.append("    return (wh == -2147483648 || (y + ").append(addSd ? "sda" : "0")
                            .append(") >= wh + ").append(offset).append(" + sd * ")
                            .append(multiplicador).append(") ? 1 : 0;\n");
                }
                case "NoiseThresholdConditionSource" -> {
                    double min = (double) Ref.llamar(nodo, "minThreshold");
                    double max = (double) Ref.llamar(nodo, "maxThreshold");
                    int idx = this.ruidos++;
                    c.append("    float v = ruidos[rbase + ").append(idx).append("];\n");
                    c.append("    return (v >= ").append(lit(min)).append(" && v <= ")
                            .append(lit(max)).append(") ? 1 : 0;\n");
                }
                case "VerticalGradientConditionSource" -> {
                    int abajo = anclaY(Ref.llamar(nodo, "trueAtAndBelow"));
                    int arriba = anclaY(Ref.llamar(nodo, "falseAtAndAbove"));
                    c.append("    if (y <= ").append(abajo).append(") { return 1; }\n");
                    c.append("    if (y >= ").append(arriba).append(") { return 0; }\n");
                    c.append("    float d = org_map((float)y, ").append(lit(abajo)).append(", ")
                            .append(lit(arriba)).append(", 1.0f, 0.0f);\n");
                    c.append("    return (org_siguienteFloat(org_semilla(x, y, z)) < d) ? 1 : 0;\n");
                }
                case "BiomeConditionSource" -> {
                    // [DELTA] (2026-10-26) EL BIT ES LA POSICION EN `nodosBioma`, no un contador:
                    // `TablaBiomas` construye la mascara con ese mismo indice. Un contador daba
                    // bits barajados (ver la nota de `compilar`). (o_O)
                    int idx = this.nodosBioma.indexOf(nodo);
                    int bit = idx >= 0 ? idx : this.biomas;
                    this.biomas++;
                    c.append("    return ((b >> ").append(bit).append(") & 1) != 0 ? 1 : 0;\n");
                }
                case "NotConditionSource" -> {
                    String dentro = condicion(Ref.llamar(nodo, "target"));
                    c.append("    return ").append(dentro).append(ARGS)
                            .append(" ? 0 : 1;\n");
                }
                case "Hole" -> c.append("    return (sd <= 0) ? 1 : 0;\n");
                case "Steep" -> c.append("    return ((b >> ").append(BIT_PENDIENTE)
                        .append(") & 1) != 0 ? 1 : 0;\n");
                case "Temperature" -> c.append("    return ((b >> ").append(BIT_TEMPERATURA)
                        .append(") & 1) != 0 ? 1 : 0;\n");
                case "AbovePreliminarySurface" -> c.append("    return (y >= minsurf) ? 1 : 0;\n");
                default -> {
                    LOGGER.warn("[W-GPU reglas] condicion desconocida: {}", tipo);
                    c.append("    return 0;\n");
                }
            }
            c.append("}\n\n");
            funciones.append(c);
            return nombre;
        }

        private String constantCond(int v) {
            String nombre = "c" + (contador++);
            funciones.append("static int ").append(nombre).append(FIRMA)
                    .append(" { return ").append(v).append("; }\n\n");
            return nombre;
        }

        /** [DELTA] El Y absoluto de un anclaje (vanilla: {@code VerticalAnchor.resolveY}). */
        private int anclaY(Object ancla) {
            if (ancla instanceof VerticalAnchor.AboveBottom ab) {
                return minGenY + ab.offset();
            }
            if (ancla instanceof VerticalAnchor.Absolute abs) {
                return abs.y();
            }
            if (ancla instanceof VerticalAnchor.BelowTop bt) {
                return minGenY + genDepth - 1 - bt.offset();
            }
            throw new IllegalArgumentException("anclaje desconocido: " + ancla);
        }
    }

    // ---- LA REFERENCIA DE CPU (independiente del emisor: recorre los nodos en Java) ----

    /**
     * [DELTA] La referencia de CPU: la MISMA maquina de estados, evaluando el arbol de reglas en
     * Java (recorriendo los nodos de vanilla). Es el blanco de la puerta: si el emisor CL y esto
     * coinciden, la transcripcion es correcta.
     */
    public static byte[] aplicarEnCpu(Object reglas, Map<BlockState, Integer> paleta, Tablas t,
                                      byte[] bloques, int[] corona,
                                      int blocksX, int blocksY, int blocksZ,
                                      int bx0, int by0, int bz0,
                                      int idRoca, int idAgua, int idLava, int idAire,
                                      java.util.function.Function<ResourceLocation,
                                              PositionalRandomFactory> factorias,
                                      int minGenY, int genDepth) {
        return aplicarEnCpu(reglas, paleta, t, bloques, corona, blocksX, blocksY, blocksZ,
                bx0, by0, bz0, idRoca, idAgua, idLava, idAire, factorias, minGenY, genDepth,
                null, null);
    }

    /**
     * [DELTA] (2026-10-29) V1-b: la misma maquina, con DITHER de frontera.
     *
     * <p>La regla de bioma es un parametro (`b`) de `evalRegla`, asi que mezclar dos biomas es
     * llamarla DOS VECES y elegir. Un bloque solo puede ser de un tipo, o sea que "blending de
     * superficie" y "dither de bloque" son el mismo mecanismo: no hay dos piezas, hay una.</p>
     *
     * <p>Si el elegido por el hash no aplica (null) se usa el otro: dejar el hueco sin pintar seria
     * un agujero en la superficie, que se ve peor que la frontera dura. (x_x)</p>
     *
     * @param bitsVecino mascara del bioma VECINO por columna (null = sin dither)
     * @param peso       peso de frontera por columna 0..255 (null = sin dither)
     */
    public static byte[] aplicarEnCpu(Object reglas, Map<BlockState, Integer> paleta, Tablas t,
                                      byte[] bloques, int[] corona,
                                      int blocksX, int blocksY, int blocksZ,
                                      int bx0, int by0, int bz0,
                                      int idRoca, int idAgua, int idLava, int idAire,
                                      java.util.function.Function<ResourceLocation,
                                              PositionalRandomFactory> factorias,
                                      int minGenY, int genDepth,
                                      long[] bitsVecino, byte[] peso) {
        byte[] out = bloques.clone();
        for (int z = 0; z < blocksZ; z++) {
            for (int x = 0; x < blocksX; x++) {
                int col = x + blocksX * z;
                int top = Math.min(corona[col] + 2, blocksY - 1);
                int sd = t.profundidad()[col];
                float sec = t.secundario()[col];
                int minsurf = t.minSuperficie()[col];
                long b = t.bits()[col];
                int rbase = col * Math.max(1, t.ruidosPorColumna());
                int sda = 0;
                int wh = SIN_AGUA;
                int sdbBase = Integer.MAX_VALUE;
                for (int y = top; y >= 0; y--) {
                    int idx = x + blocksX * (y + blocksY * z);
                    int id = out[idx];
                    if (id == idAire) {
                        sda = 0;
                        wh = SIN_AGUA;
                    } else if (id == idAgua || id == idLava) {
                        if (wh == SIN_AGUA) {
                            wh = by0 + y + 1;
                        }
                    } else {
                        int wy = by0 + y;
                        if (sdbBase >= wy) {
                            sdbBase = MUY_ABAJO;
                            for (int j = y - 1; j >= -1; j--) {
                                int idb = (j >= 0) ? out[x + blocksX * (j + blocksY * z)] : idAire;
                                if (idb == idAire || idb == idAgua || idb == idLava) {
                                    sdbBase = by0 + j + 1;
                                    break;
                                }
                            }
                        }
                        sda++;
                        int sdb = wy - sdbBase + 1;
                        if (id == idRoca) {
                            Integer nuevo;

                            // [DELTA] (2026-10-29) V1-b DITHER: dos evaluaciones y una eleccion por
                            // hash. Solo cuando la franja esta encendida Y esta columna tiene
                            // vecino: en el 90 % del mundo esto es UNA sola llamada, como siempre.
                            // El hash es el MISMO que el del kernel (enteros de 32 bits). (o_-)
                            if (OrganelliumBiomas.dither() && peso != null && bitsVecino != null
                                    && (peso[col] & 0xFF) > 0 && bitsVecino[col] != 0) {
                                Integer propio = evalRegla(reglas, paleta, bx0 + x, wy, bz0 + z,
                                        sd, sda, sdb, wh, sec, minsurf, b, t.ruidos(), rbase,
                                        factorias, minGenY, genDepth);
                                Integer otro = evalRegla(reglas, paleta, bx0 + x, wy, bz0 + z,
                                        sd, sda, sdb, wh, sec, minsurf, bitsVecino[col], t.ruidos(),
                                        rbase, factorias, minGenY, genDepth);
                                boolean usarOtro = OrganelliumBiomas.hashByte(bx0 + x, wy, bz0 + z)
                                        < (peso[col] & 0xFF);

                                nuevo = usarOtro ? otro : propio;

                                if (nuevo == null) {
                                    nuevo = usarOtro ? propio : otro;
                                }
                            } else {
                                nuevo = evalRegla(reglas, paleta, bx0 + x, wy, bz0 + z,
                                        sd, sda, sdb, wh, sec, minsurf, b, t.ruidos(), rbase,
                                        factorias, minGenY, genDepth);
                            }

                            if (nuevo != null) {
                                out[idx] = (byte) (int) nuevo;
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    private static Integer evalRegla(Object nodo, Map<BlockState, Integer> paleta,
                                     int x, int y, int z, int sd, int sda, int sdb,
                                     int wh, float sec, int minsurf, long b, float[] ruidos,
                                     int rbase,
                                     java.util.function.Function<ResourceLocation,
                                             PositionalRandomFactory> factorias,
                                     int minGenY, int genDepth) {
        if (nodo == null) {
            return null;
        }
        String tipo = nodo.getClass().getSimpleName();
        switch (tipo) {
            case "SequenceRuleSource" -> {
                for (Object hijo : (List<?>) Ref.llamar(nodo, "sequence")) {
                    Integer r = evalRegla(hijo, paleta, x, y, z, sd, sda, sdb, wh, sec, minsurf, b,
                            ruidos, rbase, factorias, minGenY, genDepth);
                    if (r != null) {
                        return r;
                    }
                }
                return null;
            }
            case "TestRuleSource" -> {
                if (!evalCond(Ref.llamar(nodo, "ifTrue"), x, y, z, sd, sda, sdb, wh, sec,
                        minsurf, b, ruidos, rbase, factorias, minGenY, genDepth)) {
                    return null;
                }
                return evalRegla(Ref.llamar(nodo, "thenRun"), paleta, x, y, z, sd, sda, sdb, wh,
                        sec, minsurf, b, ruidos, rbase, factorias, minGenY, genDepth);
            }
            case "BlockRuleSource" -> {
                return paleta.get(Ref.llamar(nodo, "resultState"));
            }
            case "Bandlands" -> {
                return null;
            }
            default -> {
                return null;
            }
        }
    }

    private static boolean evalCond(Object nodo, int x, int y, int z, int sd, int sda, int sdb,
                                    int wh, float sec, int minsurf, long b, float[] ruidos,
                                    int rbase,
                                    java.util.function.Function<ResourceLocation,
                                            PositionalRandomFactory> factorias,
                                    int minGenY, int genDepth) {
        if (nodo == null) {
            return false;
        }
        String tipo = nodo.getClass().getSimpleName();
        switch (tipo) {
            case "StoneDepthCheck" -> {
                int offset = (int) Ref.llamar(nodo, "offset");
                boolean addSd = (boolean) Ref.llamar(nodo, "addSurfaceDepth");
                int rango = (int) Ref.llamar(nodo, "secondaryDepthRange");
                boolean techo = "CEILING".equals(String.valueOf(Ref.llamar(nodo, "surfaceType")));
                int i = techo ? sdb : sda;
                int j = addSd ? sd : 0;
                int k = rango == 0 ? 0
                        : (int) net.minecraft.util.Mth.map((double) sec, -1.0, 1.0, 0.0, (double) rango);
                return i <= 1 + offset + j + k;
            }
            case "YConditionSource" -> {
                int ancla = anclaY(Ref.llamar(nodo, "anchor"), minGenY, genDepth);
                int multiplicador = (int) Ref.llamar(nodo, "surfaceDepthMultiplier");
                boolean addSd = (boolean) Ref.llamar(nodo, "addStoneDepth");
                return y + (addSd ? sda : 0) >= ancla + sd * multiplicador;
            }
            case "WaterConditionSource" -> {
                int offset = (int) Ref.llamar(nodo, "offset");
                int multiplicador = (int) Ref.llamar(nodo, "surfaceDepthMultiplier");
                boolean addSd = (boolean) Ref.llamar(nodo, "addStoneDepth");
                return wh == SIN_AGUA
                        || y + (addSd ? sda : 0) >= wh + offset + sd * multiplicador;
            }
            case "NoiseThresholdConditionSource" -> {
                // El indice lo asigna el emisor: aqui no se puede saber => la referencia recibe
                // los ruidos YA en el orden del emisor, asi que se recompila el orden aqui.
                int idx = Ref.indiceRuido(nodo);
                double min = (double) Ref.llamar(nodo, "minThreshold");
                double max = (double) Ref.llamar(nodo, "maxThreshold");
                float v = ruidos[rbase + idx];
                return v >= min && v <= max;
            }
            case "VerticalGradientConditionSource" -> {
                int abajo = anclaY(Ref.llamar(nodo, "trueAtAndBelow"), minGenY, genDepth);
                int arriba = anclaY(Ref.llamar(nodo, "falseAtAndAbove"), minGenY, genDepth);
                if (y <= abajo) {
                    return true;
                }
                if (y >= arriba) {
                    return false;
                }
                double d = net.minecraft.util.Mth.map((double) y, (double) abajo, (double) arriba,
                        1.0, 0.0);
                ResourceLocation nombre = (ResourceLocation) Ref.llamar(nodo, "randomName");
                PositionalRandomFactory fabrica = factorias.apply(nombre);
                return (double) fabrica.at(x, y, z).nextFloat() < d;
            }
            case "BiomeConditionSource" -> {
                int bit = Ref.indiceBioma(nodo);
                return ((b >> bit) & 1) != 0;
            }
            case "NotConditionSource" -> {
                return !evalCond(Ref.llamar(nodo, "target"), x, y, z, sd, sda, sdb, wh, sec,
                        minsurf, b, ruidos, rbase, factorias, minGenY, genDepth);
            }
            case "Hole" -> {
                return sd <= 0;
            }
            case "Steep" -> {
                return ((b >> BIT_PENDIENTE) & 1) != 0;
            }
            case "Temperature" -> {
                return ((b >> BIT_TEMPERATURA) & 1) != 0;
            }
            case "AbovePreliminarySurface" -> {
                return y >= minsurf;
            }
            default -> {
                return false;
            }
        }
    }

    private static int anclaY(Object ancla, int minGenY, int genDepth) {
        if (ancla instanceof VerticalAnchor.AboveBottom ab) {
            return minGenY + ab.offset();
        }
        if (ancla instanceof VerticalAnchor.Absolute abs) {
            return abs.y();
        }
        if (ancla instanceof VerticalAnchor.BelowTop bt) {
            return minGenY + genDepth - 1 - bt.offset();
        }
        throw new IllegalArgumentException("anclaje desconocido: " + ancla);
    }

    /**
     * [DELTA] El orden que asigna el emisor a los ruidos y a los biomas (para que la referencia
     * de CPU lea las MISMAS tablas): se recorre el arbol igual que el emisor.
     */
    public static void indexar(Object reglas) {
        Ref.reiniciarIndices();
        indexarNodo(reglas);
    }

    private static void indexarNodo(Object nodo) {
        if (nodo == null) {
            return;
        }
        String tipo = nodo.getClass().getSimpleName();
        switch (tipo) {
            case "SequenceRuleSource" -> {
                for (Object hijo : (List<?>) Ref.llamar(nodo, "sequence")) {
                    indexarNodo(hijo);
                }
            }
            case "TestRuleSource" -> {
                indexarCond(Ref.llamar(nodo, "ifTrue"));
                indexarNodo(Ref.llamar(nodo, "thenRun"));
            }
            case "NotConditionSource" -> indexarCond(Ref.llamar(nodo, "target"));
            default -> {
            }
        }
    }

    private static void indexarCond(Object nodo) {
        if (nodo == null) {
            return;
        }
        switch (nodo.getClass().getSimpleName()) {
            case "NoiseThresholdConditionSource" -> Ref.registrarRuido(nodo);
            case "BiomeConditionSource" -> Ref.registrarBioma(nodo);
            case "NotConditionSource" -> indexarCond(Ref.llamar(nodo, "target"));
            default -> {
            }
        }
    }

    // ---- infraestructura ----

    private static long[] programaDe(OrganelliumGpuDevice dev, Programa p) {
        synchronized (PROGRAMAS) {
            long[] pk = PROGRAMAS.get(p);
            if (pk != null) {
                return pk;
            }
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long prog = CL10.clCreateProgramWithSource(dev.context(),
                    new CharSequence[]{p.fuente()}, err);
            if (prog == 0 || err.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateProgramWithSource(reglas) fallo (err="
                        + err.get(0) + ")");
            }
            PointerBuffer devs = MemoryUtil.memCallocPointer(1);
            devs.put(0, dev.device());
            int buildErr = CL10.clBuildProgram(prog, devs, "", null, 0);
            MemoryUtil.memFree(devs);
            if (buildErr != CL10.CL_SUCCESS) {
                dev.logBuildError(prog, buildErr);
                throw new IllegalStateException("clBuildProgram(reglas) fallo (err=" + buildErr + ")");
            }
            IntBuffer kErr = BufferUtils.createIntBuffer(1);
            long kern = CL10.clCreateKernel(prog, "reglas_superficie", kErr);
            if (kern == 0 || kErr.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateKernel(reglas) fallo (err=" + kErr.get(0) + ")");
            }
            long[] out = new long[]{prog, kern};
            PROGRAMAS.put(p, out);
            return out;
        }
    }

    /**
     * [DELTA] (2026-10-26) B1-FASE 1: LAS TABLAS DE REGLAS EN EL DEVICE.
     *
     * <p>Espejo exacto del bucle de `tablasDeReglas` (misma rama, mismo orden; ver comentarios
     * P1/B2 en el llamador). Deliberado: el bioma (registro), el frio (vanilla con su LRU) y
     * el jitter (PRNG) se precalculan en el host (baratos: 3-4 ms + ~0 ms + ~0 ms medidos) y
     * se suben; el device hace el resto (profundidad, esquinas, pendiente, bits, ruidos).
     * Matematica en `double` + `FP_CONTRACT OFF` + `convert_int_rtz` (truncacion de Java):
     * bit-identico (lo probara la puerta T-fusion). `& 15`/`& ~15` son bit a bit (valen en
     * C); el `>>` aritmetico se escribe con `floordiv`.
     */
    private static final String SRC_ENSAMBLAR_TABLAS = """
            #pragma OPENCL FP_CONTRACT OFF
            static double tb_lerp(double t, double a, double b) { return a + t * (b - a); }
            static double tb_lerp2(double d, double e, double f, double g, double h, double i) {
                return tb_lerp(e, tb_lerp(d, f, g), tb_lerp(d, h, i));
            }
            static int tb_floordiv(int a, int b) {
                return a >= 0 ? a / b : ((a % b == 0) ? a / b : a / b - 1);
            }
            static int tb_tope(__global const int *alturas, int bx, int bz, int x, int z) {
                if (x < 0 || z < 0 || x >= bx || z >= bz) return 0;
                return alturas[x + bx * z] + 1;
            }
            __kernel void ensamblar_tablas(
                    __global const double *gSup, __global const double *gSupSec,
                    __global const double *gNodos,
                    __global const double *jit,
                    __global const double *esquinas,
                    __global const int *quartIds,
                    __global const long *mascaras,
                    __global const uchar *frio,
                    __global const int *alturas,
                    int baseX, int baseZ, int bx, int bz, int quartX,
                    int celdaBaseX, int celdaBaseZ, int celdasX,
                    int nNodos, int rpc, int nCols,
                    __global int *outProf, __global float *outSec,
                    __global int *outMin, __global long *outBits,
                    __global float *outRuidos) {
                int col = get_global_id(0);
                if (col >= nCols) return;
                int x = col % bx;
                int z = col / bx;
                int wx = baseX + x;
                int wz = baseZ + z;
                double g = gSup[col];
                outProf[col] = convert_int_rtz(g * 2.75 + 3.0 + jit[col]);
                outSec[col] = convert_float(gSupSec[col]);
                int celdaX = tb_floordiv(wx, 16) - celdaBaseX;
                int celdaZ = tb_floordiv(wz, 16) - celdaBaseZ;
                double s00 = esquinas[celdaZ * celdasX + celdaX];
                double s10 = esquinas[celdaZ * celdasX + celdaX + 1];
                double s01 = esquinas[(celdaZ + 1) * celdasX + celdaX];
                double s11 = esquinas[(celdaZ + 1) * celdasX + celdaX + 1];
                double dx = convert_double(convert_float(wx & 15) / 16.0f);
                double dz = convert_double(convert_float(wz & 15) / 16.0f);
                double l = floor(tb_lerp2(dx, dz, s00, s10, s01, s11));
                outMin[col] = convert_int_rtz(l) + outProf[col] - 8;
                // [DELTA] (2026-10-26) POR COLUMNA, no por quart: ver la nota de
                // `tablasReglasEnDispositivo`. Con indice de quart sobre una tabla por columna (o
                // al reves) la regla del bioma sale de OTRA columna => parches de 4x4 con el bioma
                // equivocado (medido: red_sand en forest/plains/beach).
                int qi = (wx - baseX) + bx * (wz - baseZ);
                int idBioma = quartIds[qi];
                long mascara = (idBioma < 0) ? 0L : mascaras[idBioma];
                int lx = wx & 15;
                int lz = wz & 15;
                int bX = (wx & ~15) - baseX;
                int bZ = (wz & ~15) - baseZ;
                int k0 = (lz - 1) > 0 ? (lz - 1) : 0;
                int l0 = (lz + 1) < 15 ? (lz + 1) : 15;
                int h1 = tb_tope(alturas, bx, bz, bX + lx, bZ + k0);
                int h2 = tb_tope(alturas, bx, bz, bX + lx, bZ + l0);
                bool pend = (h2 >= h1 + 4);
                if (!pend) {
                    int k1 = (lx - 1) > 0 ? (lx - 1) : 0;
                    int l1 = (lx + 1) < 15 ? (lx + 1) : 15;
                    int h3 = tb_tope(alturas, bx, bz, bX + k1, bZ + lz);
                    int h4 = tb_tope(alturas, bx, bz, bX + l1, bZ + lz);
                    pend = (h3 >= h4 + 4);
                }
                outBits[col] = mascara | ((long) frio[col] << 40) | (pend ? (1L << 41) : 0);
                for (int iN = 0; iN < rpc; iN++) {
                    outRuidos[col * rpc + iN] =
                            (iN < nNodos) ? convert_float(gNodos[iN * nCols + col]) : 0.0f;
                }
            }
            """;

    private static volatile long[] PROG_TABLAS = null;

    /** [DELTA] (2026-10-26) El programa del ensamblaje de tablas (cacheado; un hilo a la vez). */
    private static long[] programaTablas(OrganelliumGpuDevice dev) {
        long[] ya = PROG_TABLAS;
        if (ya != null && ya[0] != 0) {
            return ya;
        }
        synchronized (OrganelliumCoralReglas.class) {
            ya = PROG_TABLAS;
            if (ya != null && ya[0] != 0) {
                return ya;
            }
            java.nio.IntBuffer err = BufferUtils.createIntBuffer(1);
            long prog = CL10.clCreateProgramWithSource(dev.context(),
                    new CharSequence[]{SRC_ENSAMBLAR_TABLAS}, err);
            if (prog == 0 || err.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException(
                        "clCreateProgramWithSource(tablas) fallo (err=" + err.get(0) + ")");
            }
            PointerBuffer devs = MemoryUtil.memCallocPointer(1);
            devs.put(0, dev.device());
            int buildErr = CL10.clBuildProgram(prog, devs, "", null, 0);
            MemoryUtil.memFree(devs);
            if (buildErr != CL10.CL_SUCCESS) {
                dev.logBuildError(prog, buildErr);
                throw new IllegalStateException("clBuildProgram(tablas) fallo (err=" + buildErr
                        + ")");
            }
            java.nio.IntBuffer kErr = BufferUtils.createIntBuffer(1);
            long kern = CL10.clCreateKernel(prog, "ensamblar_tablas", kErr);
            if (kern == 0 || kErr.get(0) != CL10.CL_SUCCESS) {
                throw new IllegalStateException("clCreateKernel(tablas) fallo (err="
                        + kErr.get(0) + ")");
            }
            long[] out = new long[]{prog, kern};
            PROG_TABLAS = out;
            return out;
        }
    }

    /** [DELTA] (2026-10-26) B1: aviso lento del ensamblaje de tablas (mismo patron). */
    private static final java.util.concurrent.atomic.AtomicLong TABLAS_LENTO =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-10-26) B1-FASE 1: ensambla las tablas de reglas en el device (el bucle
     * por columna de `tablasDeReglas` menos registro, frio y jitter, que trae el host).
     * Con `false` del gate o cualquier fallo devuelve null (fallback CPU integro).
     *
     * @return {bufProf, bufSec, bufMin, bufBits, bufRuidos} en VRAM, o null.
     */
    static long[] tablasEn(OrganelliumGpuDevice dev,
                           double[] gSup, double[] gSupSec, double[] gNodosPlano,
                           double[] jit, double[] esquinas,
                           int[] quartIds, long[] mascaras, byte[] frio, int[] alturas,
                           int baseX, int baseZ, int bx, int bz, int quartX,
                           int celdaBaseX, int celdaBaseZ, int celdasX,
                           int nNodos, int rpc, int nCols) {
        if (nCols <= 0 || rpc <= 0) {
            return null;
        }
        long ctx = dev.context();
        java.nio.IntBuffer bErr = BufferUtils.createIntBuffer(1);
        // [DELTA] 28/10 peaje: 9 `clCreateBuffer` de ENTRADA por celda (las 5 salidas las crea
        // `despacharTablas`, que es comun a los dos caminos). (x_x)
        GpuPeajes.buffers(9);
        long pBuf = GpuPeajes.t0();
        long bSup = 0L;
        long bSec = 0L;
        long bNod = 0L;
        long bJit = 0L;
        long bEsq = 0L;
        long bQui = 0L;
        long bMas = 0L;
        long bFri = 0L;
        long bAlt = 0L;
        try {
            bSup = doubles(ctx, gSup, bErr);
            bSec = doubles(ctx, gSupSec, bErr);
            bNod = doubles(ctx, gNodosPlano, bErr);
            bJit = doubles(ctx, jit, bErr);
            bEsq = doubles(ctx, esquinas, bErr);
            bQui = ints(ctx, quartIds, bErr);
            bMas = longs(ctx, mascaras, bErr);
            bFri = bytesBuf(ctx, frio);
            bAlt = ints(ctx, alturas, bErr);
            if (bSup == 0 || bSec == 0 || bNod == 0 || bJit == 0 || bEsq == 0 || bQui == 0
                    || bMas == 0 || bFri == 0 || bAlt == 0
                    || bErr.get(0) != CL10.CL_SUCCESS) {
                return null;
            }
            GpuPeajes.hito(GpuPeajes.BUFFERS_REGLAS, pBuf);   // [DELTA] 28/10 coste del churn (x_x)
            return despacharTablas(dev, bSup, bSec, bNod, bJit, bEsq, bQui, bMas, bFri, bAlt,
                    baseX, baseZ, bx, bz, quartX, celdaBaseX, celdaBaseZ, celdasX,
                    nNodos, rpc, nCols);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU reglas] tablasEn fallo ({}); fallback CPU", t.toString());
            return null;
        } finally {
            int lib = 0;
            for (long b : new long[]{bSup, bSec, bNod, bJit, bEsq, bQui, bMas, bFri, bAlt}) {
                if (b != 0) {
                    CL10.clReleaseMemObject(b);
                    lib++;
                }
            }
            GpuPeajes.liberados(lib);   // [DELTA] 28/10 peaje (x_x)
        }
    }

    /**
     * [DELTA] (2026-11-01) LA MISMA TABLA, CON LOS RUIDOS DE COLUMNA LEIDOS DE VRAM. Hermana de
     * {@link #tablasEn}: la unica diferencia es de donde salen `gSup`/`gSupSec`/`gNodos`, que en
     * vez de subirse desde el host se COPIAN en el device desde el buffer del lote de ruidos
     * ({@code OrganelliumCoralRuidosGpu.columnasVariasEncolar} con {@code bigPropio}).
     *
     * <p>POR QUE: medido (G0, 01-11) `esperaRuidosCol` = 19 ms/celda, y no era trabajo: era el
     * host parado esperando a que el lote de DFCL terminara para bajar 24 KB que despues se
     * volvian a subir. Aqui no se baja nada: las copias van en la cola del device con
     * {@code event_wait_list} = el evento de la ultima copia del lote, asi que la espera la hace
     * la GPU y el host solo despacha (L1: quitar la espera, no acelerar codigo). (o_O)
     *
     * <p>LOS VALORES SON LOS MISMOS POR CONSTRUCCION: se copian los mismos bytes que el camino
     * host subiria (el `big` del lote es la concatenacion exacta de las salidas del DFCL). El gate
     * es {@code EnsamblarTablasVramTest}, que compara los 5 buffers con los del camino host.
     *
     * @param bigRuidos buffer del lote con las salidas de los arboles, una detras de otra.
     * @param offBytes  {@code offsets} del lote (en BYTES): [0] superficie, [1] secundaria,
     *                  [2..] los nodos, en el mismo orden en que el kernel los indexa.
     * @param evento    evento de la ultima copia del lote (0 = sin espera, solo si el lote es del
     *                  mismo hilo y su cola ya esta drenada).
     */
    static long[] tablasEnConRuidos(OrganelliumGpuDevice dev,
                                    long bigRuidos, int[] offBytes, long evento,
                                    double[] jit, double[] esquinas,
                                    int[] quartIds, long[] mascaras, byte[] frio, int[] alturas,
                                    int baseX, int baseZ, int bx, int bz, int quartX,
                                    int celdaBaseX, int celdaBaseZ, int celdasX,
                                    int nNodos, int rpc, int nCols) {
        if (nCols <= 0 || rpc <= 0 || bigRuidos == 0L || offBytes == null
                || offBytes.length < 2 + Math.max(0, nNodos)) {
            return null;
        }
        long ctx = dev.context();
        java.nio.IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long bSup = 0L;
        long bSec = 0L;
        long bNod = 0L;
        long bJit = 0L;
        long bEsq = 0L;
        long bQui = 0L;
        long bMas = 0L;
        long bFri = 0L;
        long bAlt = 0L;
        PointerBuffer espera = null;
        try {
            GpuPeajes.buffers(9);
            long pBuf = GpuPeajes.t0();
            long bytesCol = (long) nCols * 8L;
            bSup = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_WRITE, bytesCol, bErr);
            bSec = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_WRITE, bytesCol, bErr);
            long bytesNod = Math.max(8L, (long) nNodos * bytesCol);
            bNod = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_WRITE, bytesNod, bErr);
            bJit = doubles(ctx, jit, bErr);
            bEsq = doubles(ctx, esquinas, bErr);
            bQui = ints(ctx, quartIds, bErr);
            bMas = longs(ctx, mascaras, bErr);
            bFri = bytesBuf(ctx, frio);
            bAlt = ints(ctx, alturas, bErr);
            if (bSup == 0 || bSec == 0 || bNod == 0 || bJit == 0 || bEsq == 0 || bQui == 0
                    || bMas == 0 || bFri == 0 || bAlt == 0
                    || bErr.get(0) != CL10.CL_SUCCESS) {
                return null;
            }
            if (evento != 0L) {
                espera = MemoryUtil.memCallocPointer(1);
                espera.put(0, evento);
            }
            int e1 = CL10.clEnqueueCopyBuffer(dev.queue(), bigRuidos, bSup,
                    (long) offBytes[0], 0L, bytesCol, espera, null);
            int e2 = CL10.clEnqueueCopyBuffer(dev.queue(), bigRuidos, bSec,
                    (long) offBytes[1], 0L, bytesCol, espera, null);
            int e3 = CL10.CL_SUCCESS;
            if (nNodos > 0) {
                e3 = CL10.clEnqueueCopyBuffer(dev.queue(), bigRuidos, bNod,
                        (long) offBytes[2], 0L, bytesNod, espera, null);
            }
            if (e1 != CL10.CL_SUCCESS || e2 != CL10.CL_SUCCESS || e3 != CL10.CL_SUCCESS) {
                LOGGER.warn("[W-GPU reglas] copiar los ruidos de VRAM fallo ({},{},{});"
                        + " fallback CPU", e1, e2, e3);
                return null;
            }
            GpuPeajes.hito(GpuPeajes.BUFFERS_REGLAS, pBuf);
            return despacharTablas(dev, bSup, bSec, bNod, bJit, bEsq, bQui, bMas, bFri, bAlt,
                    baseX, baseZ, bx, bz, quartX, celdaBaseX, celdaBaseZ, celdasX,
                    nNodos, rpc, nCols);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU reglas] tablasEnConRuidos fallo ({}); fallback CPU", t.toString());
            return null;
        } finally {
            if (espera != null) {
                MemoryUtil.memFree(espera);
            }
            int lib = 0;
            for (long b : new long[]{bSup, bSec, bNod, bJit, bEsq, bQui, bMas, bFri, bAlt}) {
                if (b != 0) {
                    CL10.clReleaseMemObject(b);
                    lib++;
                }
            }
            GpuPeajes.liberados(lib);
        }
    }

    /**
     * [DELTA] (2026-11-01) EL DESPACHO, COMUN A LOS DOS CAMINOS: crea las 5 salidas, pone los 23
     * argumentos, encola y devuelve los buffers (o null, liberando lo que creo). El llamador pone
     * los 9 de ENTRADA y los libera el; aqui solo se es dueno de las 5 salidas. (o_-)
     */
    private static long[] despacharTablas(OrganelliumGpuDevice dev,
                                          long bSup, long bSec, long bNod,
                                          long bJit, long bEsq, long bQui, long bMas,
                                          long bFri, long bAlt,
                                          int baseX, int baseZ, int bx, int bz, int quartX,
                                          int celdaBaseX, int celdaBaseZ, int celdasX,
                                          int nNodos, int rpc, int nCols) {
        long ctx = dev.context();
        long queue = dev.queue();
        java.nio.IntBuffer bErr = BufferUtils.createIntBuffer(1);
        long t0 = System.nanoTime();
        GpuPeajes.buffers(5);
        long pBuf = GpuPeajes.t0();
        long oProf = 0L;
        long oSec = 0L;
        long oMin = 0L;
        long oBits = 0L;
        long oRui = 0L;
        boolean transferidas = false;
        try {
            oProf = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_WRITE,
                    (long) nCols * 4L, bErr);
            oSec = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_WRITE,
                    (long) nCols * 4L, bErr);
            oMin = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_WRITE,
                    (long) nCols * 4L, bErr);
            // [DELTA] (2026-10-26) BUG: se reservaba 4 B/columna pero el kernel escribe
            // `__global long *outBits` (8 B): `outBits[col] = mascara | (frio << 40) | ...`.
            // O sea, el kernel escribia el DOBLE de la reserva => escritura FUERA DE RANGO en la
            // GPU. Estaba DORMIDO porque `tablasEn` solo lo llamaba el test, y ese test estaba
            // muerto por la firma. Al encender `ENSAMBLE_RINON` por defecto se activaba en
            // produccion. (o_O)
            oBits = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_WRITE,
                    (long) nCols * 8L, bErr);
            oRui = CL10.clCreateBuffer(ctx, (long) CL10.CL_MEM_READ_WRITE,
                    (long) nCols * rpc * 4L, bErr);
            if (oProf == 0 || oSec == 0 || oMin == 0 || oBits == 0 || oRui == 0
                    || bErr.get(0) != CL10.CL_SUCCESS) {
                return null;
            }
            long[] pk = programaTablas(dev);
            long kern = pk[1];
            if (pk[0] == 0 || kern == 0) {
                return null;
            }
            GpuPeajes.hito(GpuPeajes.BUFFERS_REGLAS, pBuf);
            int a = 0;
            CL10.clSetKernelArg1p(kern, a++, bSup);
            CL10.clSetKernelArg1p(kern, a++, bSec);
            CL10.clSetKernelArg1p(kern, a++, bNod);
            CL10.clSetKernelArg1p(kern, a++, bJit);
            CL10.clSetKernelArg1p(kern, a++, bEsq);
            CL10.clSetKernelArg1p(kern, a++, bQui);
            CL10.clSetKernelArg1p(kern, a++, bMas);
            CL10.clSetKernelArg1p(kern, a++, bFri);
            CL10.clSetKernelArg1p(kern, a++, bAlt);
            CL10.clSetKernelArg1i(kern, a++, baseX);
            CL10.clSetKernelArg1i(kern, a++, baseZ);
            CL10.clSetKernelArg1i(kern, a++, bx);
            CL10.clSetKernelArg1i(kern, a++, bz);
            CL10.clSetKernelArg1i(kern, a++, quartX);
            CL10.clSetKernelArg1i(kern, a++, celdaBaseX);
            CL10.clSetKernelArg1i(kern, a++, celdaBaseZ);
            CL10.clSetKernelArg1i(kern, a++, celdasX);
            CL10.clSetKernelArg1i(kern, a++, nNodos);
            CL10.clSetKernelArg1i(kern, a++, rpc);
            CL10.clSetKernelArg1i(kern, a++, nCols);
            CL10.clSetKernelArg1p(kern, a++, oProf);
            CL10.clSetKernelArg1p(kern, a++, oSec);
            CL10.clSetKernelArg1p(kern, a++, oMin);
            CL10.clSetKernelArg1p(kern, a++, oBits);
            CL10.clSetKernelArg1p(kern, a++, oRui);
            PointerBuffer gws = MemoryUtil.memCallocPointer(1);
            gws.put(0, ((long) nCols + 63L) / 64L * 64L);
            PointerBuffer lws = MemoryUtil.memCallocPointer(1);
            lws.put(0, 64);
            try {
                long tE = GpuPeajes.t0();   // [DELTA] 28/10 peaje (x_x)
                int err = CL10.clEnqueueNDRangeKernel(queue, kern, 1, null, gws, lws, null,
                        GpuPerfil.evento("tablas"));
                GpuPeajes.encolar(tE);
                if (err != CL10.CL_SUCCESS) {
                    return null;
                }
                if (!OrganelliumCoralGpu.SIN_DRENES) {
                    long tF = System.nanoTime();
                    CL10.clFinish(queue);
                    GpuPeajes.finish(tF);
                }
            } finally {
                MemoryUtil.memFree(gws);
                MemoryUtil.memFree(lws);
            }
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            if (ms >= 40 && TABLAS_LENTO.incrementAndGet() <= 8) {
                LOGGER.info("[W-GPU reglas] tablas LENTO: cols={} {}ms", nCols, ms);
            }
            transferidas = true;
            return new long[]{oProf, oSec, oMin, oBits, oRui};
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU reglas] despacharTablas fallo ({}); fallback CPU", t.toString());
            return null;
        } finally {
            // [DELTA] (2026-11-01) Las ENTRADAS no son de aqui: las libera el que las creo. Antes
            // este `finally` liberaba las 9 de entrada y las 5 de salida porque todo vivia en el
            // mismo metodo; al partir el despacho, cada uno libera lo suyo (y el doble release
            // habria petado el contexto). (x_x)
            if (!transferidas) {
                if (oProf != 0) CL10.clReleaseMemObject(oProf);
                if (oSec != 0) CL10.clReleaseMemObject(oSec);
                if (oMin != 0) CL10.clReleaseMemObject(oMin);
                if (oBits != 0) CL10.clReleaseMemObject(oBits);
                if (oRui != 0) CL10.clReleaseMemObject(oRui);
                GpuPeajes.liberados(5);
            }
        }
    }

    /** [DELTA] (2026-10-26) B1: doubles del host (los ruidos de P1 son `double[]`). */
    private static long doubles(long ctx, double[] arr, java.nio.IntBuffer err) {
        java.nio.ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(8, arr.length * 8));
        bb.asDoubleBuffer().put(arr);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }

    /** [DELTA] (2026-10-26) B1: bytes del host (frio por columna). */
    private static long bytesBuf(long ctx, byte[] arr) {
        java.nio.IntBuffer err = BufferUtils.createIntBuffer(1);
        long buf = CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR,
                bytes0(arr), err);
        if (buf == 0 || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(reglas bytes) fallo (err="
                    + err.get(0) + ")");
        }
        return buf;
    }

    private static java.nio.ByteBuffer bytes0(byte[] arr) {
        java.nio.ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(1, arr.length));
        bb.put(arr);
        bb.rewind();
        return bb;
    }

    private static void dispatch(OrganelliumGpuDevice dev, long kern, int n) {
        PointerBuffer gws = MemoryUtil.memCallocPointer(1);
        gws.put(0, ((long) n + 63L) / 64L * 64L);
        PointerBuffer lws = MemoryUtil.memCallocPointer(1);
        lws.put(0, 64);
        CL10.clEnqueueNDRangeKernel(dev.queue(), kern, 1, null, gws, lws, null,
                GpuPerfil.evento("reglas"));
        if (!OrganelliumCoralGpu.SIN_DRENES) {
            CL10.clFinish(dev.queue());
        }
        MemoryUtil.memFree(gws);
        MemoryUtil.memFree(lws);
    }

    private static ByteBuffer bytes(byte[] arr) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(1, arr.length));
        bb.put(arr);
        bb.rewind();
        return bb;
    }

    private static long ints(long ctx, int[] arr, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(1, arr.length * 4));
        bb.asIntBuffer().put(arr);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }

    private static long longs(long ctx, long[] arr, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(8, arr.length * 8));
        bb.asLongBuffer().put(arr);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }

    private static long floats(long ctx, float[] arr, IntBuffer err) {
        ByteBuffer bb = BufferUtils.createByteBuffer(Math.max(4, arr.length * 4));
        bb.asFloatBuffer().put(arr);
        return CL10.clCreateBuffer(ctx,
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, bb, err);
    }

    /**
     * [DELTA] EL ESPIA: los tipos de {@code SurfaceRules} son package-private =&gt; sus accesores
     * se llaman por {@link MethodHandle} (cacheado). Cuando el AT se libere, esto se cambia por
     * llamadas directas (es local: mismo nombre de metodo).
     */
    static final class Ref {
        private static final Class<?> C_SEQ = buscar("SequenceRuleSource");
        private static final Class<?> C_TEST = buscar("TestRuleSource");
        private static final Class<?> C_BLOCK = buscar("BlockRuleSource");
        private static final Map<Class<?>, Map<String, java.lang.reflect.Method>> METODOS =
                new java.util.concurrent.ConcurrentHashMap<>();
        private static final Map<Object, Integer> RUIDOS = new IdentityHashMap<>();
        private static final Map<Object, Integer> BIOMAS = new IdentityHashMap<>();
        private static int ruidos;
        private static int biomas;

        private Ref() {
        }

        private static Class<?> buscar(String simple) {
            try {
                return Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$" + simple);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }

        static void reiniciarIndices() {
            RUIDOS.clear();
            BIOMAS.clear();
            ruidos = 0;
            biomas = 0;
        }

        static void registrarRuido(Object nodo) {
            if (!RUIDOS.containsKey(nodo)) {
                RUIDOS.put(nodo, ruidos++);
            }
        }

        static void registrarBioma(Object nodo) {
            if (!BIOMAS.containsKey(nodo)) {
                BIOMAS.put(nodo, biomas++);
            }
        }

        static int indiceRuido(Object nodo) {
            Integer i = RUIDOS.get(nodo);
            if (i == null) {
                registrarRuido(nodo);
                i = RUIDOS.get(nodo);
            }
            return i;
        }

        static int indiceBioma(Object nodo) {
            Integer i = BIOMAS.get(nodo);
            if (i == null) {
                registrarBioma(nodo);
                i = BIOMAS.get(nodo);
            }
            return i;
        }

        /** [DELTA] Llama a un accesor publico de un tipo package-private (Method cacheado). */
        static Object llamar(Object nodo, String metodo) {
            Class<?> c = nodo.getClass();
            Map<String, java.lang.reflect.Method> m = METODOS.computeIfAbsent(c,
                    k -> new java.util.concurrent.ConcurrentHashMap<>());
            java.lang.reflect.Method mm = m.get(metodo);
            if (mm == null) {
                try {
                    mm = c.getMethod(metodo);
                    mm.setAccessible(true);
                } catch (NoSuchMethodException e) {
                    throw new IllegalStateException("no existe " + c.getSimpleName() + "."
                            + metodo + "()", e);
                }
                m.put(metodo, mm);
            }
            try {
                return mm.invoke(nodo);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("fallo " + metodo + "()", e);
            }
        }

        /** [DELTA] El predicado de bioma de una condicion (campo privado: no hay accesor). */
        @SuppressWarnings("unchecked")
        static Predicate<ResourceKey<Biome>> predicadoBioma(Object nodo) {
            try {
                java.lang.reflect.Field f = nodo.getClass().getDeclaredField("biomeNameTest");
                f.setAccessible(true);
                return (Predicate<ResourceKey<Biome>>) f.get(nodo);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("no se pudo leer biomeNameTest", e);
            }
        }
    }

    /** [DELTA] Los nodos de bioma del arbol, en el ORDEN que usa el emisor (para las tablas). */
    public static List<Object> nodosDeBioma(Object reglas) {
        List<Object> out = new ArrayList<>();
        recogerBiomas(reglas, out);
        // [DELTA] (2026-10-26) SIN DUPLICADOS, Y ES UN ARREGLO DE UN BUG REAL: la mascara es un
        // `int` de 32 bits y el arbol tiene 39 nodos de bioma porque el MISMO nodo aparece en varias
        // ramas. `1 << 35` en Java es `1 << (35 % 32)` = `1 << 3`, o sea que el nodo 35 (que casa con
        // `beach`) encendia el bit 3 (que es `badlands`) => la regla de la meseta disparaba en la
        // playa y ponia `red_sand`. Medido: `predicado(nodos[3])=false` con el bit 3 encendido.
        // Deduplicando por IDENTIDAD los indices bajan y caben en el int (ver BIT_TEMPERATURA).
        // (o_O)
        List<Object> unicos = new ArrayList<>(out.size());
        for (Object n : out) {
            boolean ya = false;
            for (Object u : unicos) {
                if (u == n) {
                    ya = true;
                    break;
                }
            }
            if (!ya) {
                unicos.add(n);
            }
        }
        return unicos;
    }

    /**
     * [DELTA] TODOS los bloques que las reglas pueden colocar (para que la paleta del cuadro los
     * tenga ANTES de compilar: un estado que no esta en la paleta no se puede emitir y la
     * superficie saldria generica =&gt; la paleta se siembra con esta lista).
     */
    public static List<BlockState> estadosDeLasReglas(Object reglas) {
        List<BlockState> out = new ArrayList<>();
        recogerEstados(reglas, out);
        return out;
    }

    private static void recogerEstados(Object nodo, List<BlockState> out) {
        if (nodo == null) {
            return;
        }
        switch (nodo.getClass().getSimpleName()) {
            case "SequenceRuleSource" -> {
                for (Object hijo : (List<?>) Ref.llamar(nodo, "sequence")) {
                    recogerEstados(hijo, out);
                }
            }
            case "TestRuleSource" -> recogerEstados(Ref.llamar(nodo, "thenRun"), out);
            case "BlockRuleSource" -> {
                Object estado = Ref.llamar(nodo, "resultState");
                if (estado instanceof BlockState bs && !out.contains(bs)) {
                    out.add(bs);
                }
            }
            default -> {
            }
        }
    }

    /** [DELTA] El predicado de bioma de una condicion (el que usa vanilla para decidir). */
    public static Predicate<ResourceKey<Biome>> predicadoDeBioma(Object nodo) {
        return Ref.predicadoBioma(nodo);
    }

    /**
     * [DELTA] Los nodos {@code noise_threshold} del arbol, en el ORDEN de los slots del emisor
     * (el indice i de la lista = la columna i de la tabla de ruidos).
     */
    public static List<Object> nodosDeRuido(Object reglas) {
        List<Object> out = new ArrayList<>();
        recogerRuidos(reglas, out);
        return out;
    }

    private static void recogerBiomas(Object nodo, List<Object> out) {
        if (nodo == null) {
            return;
        }
        switch (nodo.getClass().getSimpleName()) {
            case "SequenceRuleSource" -> {
                for (Object hijo : (List<?>) Ref.llamar(nodo, "sequence")) {
                    recogerBiomas(hijo, out);
                }
            }
            case "TestRuleSource" -> {
                recogerBiomasCond(Ref.llamar(nodo, "ifTrue"), out);
                recogerBiomas(Ref.llamar(nodo, "thenRun"), out);
            }
            default -> {
            }
        }
    }

    private static void recogerBiomasCond(Object nodo, List<Object> out) {
        if (nodo == null) {
            return;
        }
        switch (nodo.getClass().getSimpleName()) {
            case "BiomeConditionSource" -> out.add(nodo);
            case "NotConditionSource" -> recogerBiomasCond(Ref.llamar(nodo, "target"), out);
            default -> {
            }
        }
    }

    /** [DELTA] Cuantos ruidos distintos usa el arbol (para dimensionar la tabla). */
    public static int ruidosDelArbol(Object reglas) {
        List<Object> ruidosNodos = new ArrayList<>();
        recogerRuidos(reglas, ruidosNodos);
        return ruidosNodos.size();
    }

    private static void recogerRuidos(Object nodo, List<Object> out) {
        if (nodo == null) {
            return;
        }
        switch (nodo.getClass().getSimpleName()) {
            case "SequenceRuleSource" -> {
                for (Object hijo : (List<?>) Ref.llamar(nodo, "sequence")) {
                    recogerRuidos(hijo, out);
                }
            }
            case "TestRuleSource" -> {
                recogerRuidosCond(Ref.llamar(nodo, "ifTrue"), out);
                recogerRuidos(Ref.llamar(nodo, "thenRun"), out);
            }
            default -> {
            }
        }
    }

    private static void recogerRuidosCond(Object nodo, List<Object> out) {
        if (nodo == null) {
            return;
        }
        switch (nodo.getClass().getSimpleName()) {
            case "NoiseThresholdConditionSource" -> out.add(nodo);
            case "NotConditionSource" -> recogerRuidosCond(Ref.llamar(nodo, "target"), out);
            default -> {
            }
        }
    }

    /** [DELTA] El ruido de una condicion (para que el llamador rellene la tabla). */
    public static NormalNoise ruidoDe(Object nodo,
                                      java.util.function.Function<ResourceKey<NormalNoise.NoiseParameters>,
                                              NormalNoise> fabrica) {
        @SuppressWarnings("unchecked")
        ResourceKey<NormalNoise.NoiseParameters> clave = (ResourceKey<NormalNoise.NoiseParameters>)
                Ref.llamar(nodo, "noise");
        return fabrica.apply(clave);
    }
}
