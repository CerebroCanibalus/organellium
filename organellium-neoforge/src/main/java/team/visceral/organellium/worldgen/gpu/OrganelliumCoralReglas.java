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

    /** Los bits reservados de la mascara por columna (los biomas usan los bits 0..23). */
    public static final int BIT_TEMPERATURA = 24;
    public static final int BIT_PENDIENTE = 25;

    /** El centinela de vanilla para "no hay piedra debajo" ({@code WAY_BELOW_MIN_Y}). */
    public static final int MUY_ABAJO = -32512;

    private OrganelliumCoralReglas() {
    }

    /**
     * [DELTA] Las tablas POR COLUMNA de la celda (el indice de columna es {@code x + blocksX*z}).
     */
    public record Tablas(int[] profundidad, float[] secundario, int[] minSuperficie,
                         int[] bits, float[] ruidos, int ruidosPorColumna) {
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
            __kernel void reglas_superficie(__global uchar *bloques,
                                            __global const int *corona,
                                            __global const int *profundidad,
                                            __global const float *secundario,
                                            __global const int *minSuperficie,
                                            __global const int *bits,
                                            __global const float *ruidos,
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
                int b = bits[col];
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
                            int nuevo = __RAIZ__(bx0 + x, wy, bz0 + z, sd, sda, sdb, wh,
                                                 sec, minsurf, b, ruidos, rbase);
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
    public static Programa compilar(Object reglas, Map<BlockState, Integer> paleta,
                                    int minGenY, int genDepth) {
        Emisor e = new Emisor(paleta, minGenY, genDepth);
        String raiz = e.regla(reglas);
        StringBuilder src = new StringBuilder(PRELUDIO).append('\n');
        src.append(e.funciones);
        src.append('\n').append(KERNEL.replace("__RAIZ__", raiz));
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
        long[] pk = programaDe(dev, prog);
        long ctx = dev.context();
        long kern = pk[1];
        IntBuffer err = BufferUtils.createIntBuffer(1);
        int n = blocksX * blocksZ;

        long bufProf = ints(ctx, t.profundidad(), err);
        long bufSec = floats(ctx, t.secundario(), err);
        long bufMin = ints(ctx, t.minSuperficie(), err);
        long bufBits = ints(ctx, t.bits(), err);
        long bufRuidos = floats(ctx, t.ruidos(), err);
        if (bufProf == 0 || bufSec == 0 || bufMin == 0 || bufBits == 0 || bufRuidos == 0
                || err.get(0) != CL10.CL_SUCCESS) {
            throw new IllegalStateException("clCreateBuffer(reglas) fallo (err=" + err.get(0) + ")");
        }
        try {
            int a = 0;
            CL10.clSetKernelArg1p(kern, a++, bufBloques);
            CL10.clSetKernelArg1p(kern, a++, bufCorona);
            CL10.clSetKernelArg1p(kern, a++, bufProf);
            CL10.clSetKernelArg1p(kern, a++, bufSec);
            CL10.clSetKernelArg1p(kern, a++, bufMin);
            CL10.clSetKernelArg1p(kern, a++, bufBits);
            CL10.clSetKernelArg1p(kern, a++, bufRuidos);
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
            CL10.clSetKernelArg1i(kern, a++, Math.max(1, t.ruidosPorColumna()));

            dispatch(dev, kern, n);
        } finally {
            CL10.clReleaseMemObject(bufProf);
            CL10.clReleaseMemObject(bufSec);
            CL10.clReleaseMemObject(bufMin);
            CL10.clReleaseMemObject(bufBits);
            CL10.clReleaseMemObject(bufRuidos);
        }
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
                + " float sec, int minsurf, int b, __global const float *ruidos, int rbase)";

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
                    int bit = this.biomas++;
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
        byte[] out = bloques.clone();
        for (int z = 0; z < blocksZ; z++) {
            for (int x = 0; x < blocksX; x++) {
                int col = x + blocksX * z;
                int top = Math.min(corona[col] + 2, blocksY - 1);
                int sd = t.profundidad()[col];
                float sec = t.secundario()[col];
                int minsurf = t.minSuperficie()[col];
                int b = t.bits()[col];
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
                            Integer nuevo = evalRegla(reglas, paleta, bx0 + x, wy, bz0 + z,
                                    sd, sda, sdb, wh, sec, minsurf, b, t.ruidos(), rbase,
                                    factorias, minGenY, genDepth);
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
                                     int wh, float sec, int minsurf, int b, float[] ruidos,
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
                                    int wh, float sec, int minsurf, int b, float[] ruidos,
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

    private static void dispatch(OrganelliumGpuDevice dev, long kern, int n) {
        PointerBuffer gws = MemoryUtil.memCallocPointer(1);
        gws.put(0, ((long) n + 63L) / 64L * 64L);
        PointerBuffer lws = MemoryUtil.memCallocPointer(1);
        lws.put(0, 64);
        CL10.clEnqueueNDRangeKernel(dev.queue(), kern, 1, null, gws, lws, null,
                GpuPerfil.evento("reglas"));
        CL10.clFinish(dev.queue());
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
        return out;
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
