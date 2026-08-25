package team.visceral.organellium.impl.server.gpu;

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
 * trilerp con deltas enteros — equivalente al cache de corners de NoiseInterpolator
 * porque el wrapped es puro).
 *
 * <p>REGLA DE PARIDAD: cada emision replica el orden de operaciones Java exacto,
 * incluyendo FP32 en splines (lerpf, linearExtend) y divisiones enteras->double
 * de los deltas del interpolador.
 */
public final class OrganelliumDfClCompiler {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    public static final int LEAF_STRIDE = 8;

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

        Compiled(String src, List<NormalNoise> leaves, byte[] perms, double[] oxys,
                 double[] amps, double[] leafParams) {
            this.kernelSource = src;
            this.leafOrder = leaves;
            this.perms = perms;
            this.oxys = oxys;
            this.amps = amps;
            this.leafParams = leafParams;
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
    private static boolean fieldsInit;

    // Emisión actual (funciones separadas vs kernel body).
    private final StringBuilder functions = new StringBuilder();
    private final List<NormalNoise> leafOrder = new ArrayList<>();
    private final List<byte[]> permBlobs = new ArrayList<>();
    private final List<double[]> oxyBlobs = new ArrayList<>();
    private final List<double[]> ampBlobs = new ArrayList<>();
    private final Map<DensityFunction, String> funcCache = new IdentityHashMap<>();
    private final Map<CubicSpline<?, ?>, String> splineCache = new IdentityHashMap<>();
    private int levelOffset = 0;
    private int varIdx = 0;
    private int funcIdx = 0;
    private CellParams cellParams; // null = interpolated no permitido

    private OrganelliumDfClCompiler(CellParams cp) {
        this.cellParams = cp;
    }

    /** Compila sin modo interpolador (markers = passthrough standalone). */
    public static Compiled compile(DensityFunction root) {
        return compile(root, null);
    }

    public static synchronized Compiled compile(DensityFunction root, CellParams cp) {
        OrganelliumDfClCompiler c = new OrganelliumDfClCompiler(cp);
        c.initFields();
        String result = c.emitCall(root, "ix", "iy", "iz");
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
        return ensureFunction(df) + "(" + px + "," + py + "," + pz
                + ",allPerms,allOxys,allAmps,leafParams)";
    }

    /** Registra df como funcion standalone y retorna SOLO su nombre. */
    private String ensureFunction(DensityFunction df) {
        String cached = funcCache.get(df);
        if (cached != null) {
            return cached;
        }
        String fname = "fn" + (funcIdx++);
        funcCache.put(df, fname);
        LOGGER.info("[dfcl] fn{} <= {}", fname, df.getClass().getSimpleName());

        StringBuilder fnBody = new StringBuilder();
        String expr = emit(df, "cx", "cy", "cz", fnBody); // puede registrar sub-funciones recursivamente
        LOGGER.info("[dfcl] fn{} body={} chars, expr={}", fname, fnBody.length(), expr);
        functions.append(String.format(
                "static double %s(int cx, int cy, int cz, __global const uchar* allPerms,"
                        + " __global const double* allOxys, __global const double* allAmps,"
                        + " __global const double* leafParams) {\n%s    return %s;\n}\n",
                fname, fnBody, expr));
        return fname;
    }

    private String nextVar() {
        return "v" + (varIdx++);
    }

    /** Emite sentencias + expresion final para df en el contexto actual (px/py/pz). */
    private String emit(DensityFunction df, String ix, String iy, String iz, StringBuilder sb) {
        LOGGER.info("[dfcl] emit {} ({})", df.getClass().getSimpleName(),
                Integer.toHexString(System.identityHashCode(df)));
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
            if (mk.type() == DensityFunctions.Marker.Type.Interpolated && cellParams != null) {
                return emitInterpolated(mk.wrapped(), ix, iy, iz, sb);
            }
            return emit(mk.wrapped(), ix, iy, iz, sb);
        }
        // Spline
        if (df instanceof DensityFunctions.Spline s) {
            String fname = splineFunc(s.spline());
            String v = nextVar();
            sb.append(String.format(
                    "    double %s = (double)%s(%s, %s, %s, allPerms, allOxys, allAmps, leafParams);\n",
                    v, fname, ix, iy, iz));
            return v;
        }
        throw new UnsupportedOperationException(
                "G3b: nodo no soportado: " + df.getClass().getName());
    }

    /**
     * Interpolado en modo esquinas: evalua el wrapped en las 8 esquinas de la celda
     * y trilerpa con deltas enteros (replica exacta de NoiseChunk.NoiseInterpolator).
     */
    private String emitInterpolated(DensityFunction wrapped, String ix, String iy, String iz, StringBuilder sb) {
        int cw = cellParams.cellWidth();
        int ch = cellParams.cellHeight();
        // Registrar el wrapped como funcion y obtener SOLO el nombre (los puntos de
        // llamada reales son las esquinas de la celda, no cx/cy/cz literales).
        String innerFn = ensureFunction(wrapped);

        String v = nextVar();
        // SIN llaves: los vars deben quedar en scope del kernel (nombres únicos).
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
                            + " __global const double* leafParams) {\n    return %sf;\n}\n",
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
            for (int i = 0; i < len; i++) {
                childCalls[i] = splineFunc((CubicSpline<?, ?>) mp.values().get(i));
            }

            // v6/v7 dependen del intervalo runtime (istart): if-chain de llamadas hijas.
            String argsP = "ix, iy, iz, allPerms, allOxys, allAmps, leafParams";
            StringBuilder v6chain = new StringBuilder();
            StringBuilder v7chain = new StringBuilder();
            for (int i = 0; i < len; i++) {
                String call = childCalls[i] + "(" + argsP + ")";
                v6chain.append(i == 0 ? "if" : "else if").append(" (istart == ").append(i).append(") v6 = ").append(call).append(";\n");
                v7chain.append(i == 0 ? "if" : "else if").append(" (istart == ").append(i - 1).append(") v7 = ").append(call).append(";\n");
            }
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
                    childCalls[0] + "(" + argsP + ")", childCalls[len - 1] + "(" + argsP + ")",
                    v6chain.toString(), v7chain.toString()));
            return fname;
        }
        throw new UnsupportedOperationException("spline node: " + spline.getClass());
    }

    // ---------- empaquetado hojas ----------

    private int registerLeaf(NormalNoise nn) {
        try {
            PerlinNoise first = (PerlinNoise) fNNFirst.get(nn);
            PerlinNoise second = (PerlinNoise) fNNSecond.get(nn);
            append(packPerlin(first));
            append(packPerlin(second));
            leafOrder.add(nn);
            return leafOrder.size() - 1;
        } catch (Throwable t) {
            throw new IllegalStateException("registro hoja", t);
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
        if (!Double.isNaN(d) && !Double.isInfinite(d)) {
            return Double.toHexString(d);
        }
        throw new IllegalArgumentException("literal no finito");
    }

    private static String flit(float f) {
        if (!Float.isNaN(f) && !Float.isInfinite(f)) {
            return Float.toHexString(f);
        }
        throw new IllegalArgumentException("literal float no finito");
    }

    private Compiled finish(String resultExpr) {
        double[] leafParams = new double[Math.max(1, leafOrder.size() * LEAF_STRIDE)];
        int cursor = 0;
        try {
            for (int i = 0; i < leafOrder.size(); i++) {
                PerlinNoise first = (PerlinNoise) fNNFirst.get(leafOrder.get(i));
                PerlinNoise second = (PerlinNoise) fNNSecond.get(leafOrder.get(i));
                double vf = (double) fNNValueFactor.get(leafOrder.get(i));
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

        byte[] perms = concatBytes(permBlobs);
        double[] oxys = concatDoubles(oxyBlobs);
        double[] amps = concatDoubles(ampBlobs);
        if (perms.length == 0) {
            perms = new byte[256];
            oxys = new double[]{0, 0, 0};
            amps = new double[]{0};
        }

        // Orden del programa: constantes+funciones de spline/df ANTES del kernel.
        String src = KERNEL_TEMPLATE
                .replace("__FUNCS__", functions.toString())
                .replace("__BODY__", "")
                .replace("__RESULT__", resultExpr);
        LOGGER.info("[W-GPU dfcl] arbol compilado: hojas={} niveles={} funcs={}",
                leafOrder.size(), levelOffset, funcIdx);
        return new Compiled(src, leafOrder, perms, oxys, amps, leafParams);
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
            static double improved_sample(__global const uchar *perm,
                                          double xo, double yo, double zo,
                                          double px, double py, double pz) {
                double d0 = px + xo;
                double d1 = py + yo;
                double d2 = pz + zo;
                int xi = mth_floor(d0);
                int yi = mth_floor(d1);
                int zi = mth_floor(d2);
                double dx = d0 - (double)xi;
                double dy = d1 - (double)yi;
                double dz = d2 - (double)zi;
                int pi = perm[xi & 0xFF];
                int pj = perm[(xi + 1) & 0xFF];
                int pk = perm[(pi + yi) & 0xFF];
                int pl = perm[(pi + yi + 1) & 0xFF];
                int pi1 = perm[(pj + yi) & 0xFF];
                int pj1 = perm[(pj + yi + 1) & 0xFF];
                double g00 = grad_dot(perm[(pk + zi) & 0xFF], dx, dy, dz);
                double g10 = grad_dot(perm[(pi1 + zi) & 0xFF], dx - 1.0, dy, dz);
                double g01 = grad_dot(perm[(pl + zi) & 0xFF], dx, dy - 1.0, dz);
                double g11 = grad_dot(perm[(pj1 + zi) & 0xFF], dx - 1.0, dy - 1.0, dz);
                double g001 = grad_dot(perm[(pk + zi + 1) & 0xFF], dx, dy, dz - 1.0);
                double g101 = grad_dot(perm[(pi1 + zi + 1) & 0xFF], dx - 1.0, dy, dz - 1.0);
                double g011 = grad_dot(perm[(pl + zi + 1) & 0xFF], dx, dy - 1.0, dz - 1.0);
                double g111 = grad_dot(perm[(pj1 + zi + 1) & 0xFF], dx - 1.0, dy - 1.0, dz - 1.0);
                double sx = mth_smoothstep(dx);
                double sy = mth_smoothstep(dy);
                double sz = mth_smoothstep(dz);
                double z0 = mth_lerp(sy, mth_lerp(sx, g00, g10), mth_lerp(sx, g01, g11));
                double z1 = mth_lerp(sy, mth_lerp(sx, g001, g101), mth_lerp(sx, g011, g111));
                return mth_lerp(sz, z0, z1);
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
            static double leaf_eval(int li, double lx, double ly, double lz,
                                    __global const uchar *allPerms,
                                    __global const double *allOxys,
                                    __global const double *allAmps,
                                    __global const double *leafParams) {
                int base = li * 8;
                int type = (int)leafParams[base + 0];
                if (type == 0) {
                    return perlin_core(allPerms + (long)(int)leafParams[base + 1] * 256,
                                       allOxys + (long)(int)leafParams[base + 1] * 3,
                                       allAmps + (int)leafParams[base + 1],
                                       (int)leafParams[base + 2],
                                       leafParams[base + 3], leafParams[base + 4], lx, ly, lz);
                }
                return normal_core(allPerms, allOxys, allAmps,
                                   (int)leafParams[base + 1], (int)leafParams[base + 2],
                                   leafParams[base + 3], leafParams[base + 4],
                                   leafParams[base + 5], lx, ly, lz);
            }

            __FUNCS__

            __kernel void df_eval(__global const int *ixs,
                                  __global const int *iys,
                                  __global const int *izs,
                                  __global const uchar *allPerms,
                                  __global const double *allOxys,
                                  __global const double *allAmps,
                                  __global const double *leafParams,
                                  __global double *out,
                                  const int n) {
                int gid = get_global_id(0);
                if (gid >= n) return;
                int ix = ixs[gid];
                int iy = iys[gid];
                int iz = izs[gid];

                out[gid] = __RESULT__;
            }
            """;
}
