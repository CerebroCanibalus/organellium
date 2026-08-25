package team.visceral.organellium.impl.server.gpu;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * [DELTA] W-GPU G3b-0: compilador de árboles de DensityFunctions a OpenCL C.
 *
 * <p>Nodos soportados (puros, sin estado del NoiseChunk):
 * Constant, YClampedGradient, Noise, RangeChoice, Ap2 (ADD/MUL/MIN/MAX),
 * Mapped (ABS/SQUARE/CUBE/HALF_NEGATIVE/QUARTER_NEGATIVE/SQUEEZE).
 *
 * <p>Hojas: NormalNoise vanilla (dos stacks de octavas inline en CL).
 *
 * <p>REGLA DE PARIDAD: cada emisión replica el orden de operaciones Java exacto.
 */
public final class OrganelliumDfClCompiler {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    public static final int LEAF_STRIDE = 8;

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

    private final StringBuilder body = new StringBuilder();
    private final List<NormalNoise> leafOrder = new ArrayList<>();
    private final List<byte[]> permBlobs = new ArrayList<>();
    private final List<double[]> oxyBlobs = new ArrayList<>();
    private final List<double[]> ampBlobs = new ArrayList<>();
    private int levelOffset = 0;
    private int varIdx = 0;

    private OrganelliumDfClCompiler() {
    }

    public static synchronized Compiled compile(DensityFunction root) {
        OrganelliumDfClCompiler c = new OrganelliumDfClCompiler();
        c.initFields();
        String expr = c.emit(root);
        return c.finish(expr);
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

    private String nextVar() {
        return "v" + (varIdx++);
    }

    /** Convierte un int[] de coordenadas a double[] para evaluar el MISMO arbol en Java. */
    public static DensityFunction.FunctionContext contextAt(int x, int y, int z) {
        // FunctionContext es interface con 3 abstract (blockX/Y/Z); el resto son defaults.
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

    private String emit(DensityFunction df) {
        if (df instanceof DensityFunctions.Constant c) {
            return lit(c.value());
        }
        if (df instanceof DensityFunctions.YClampedGradient g) {
            // Mth.clampedMap(by, fromY, toY, fromValue, toValue)
            //  = clampedLerp(fromV, toV, inverseLerp(by, fromY, toY))
            // SIN llaves: los temps deben quedar en scope del kernel (nombres únicos).
            String t = nextVar();
            String v = nextVar();
            body.append(String.format("double %s = ((double)iy - %s) / (%s - %s);\n",
                    t, lit((double) g.fromY()), lit((double) g.toY()), lit((double) g.fromY())));
            body.append(String.format("%s = %s < 0.0 ? 0.0 : (%s > 1.0 ? 1.0 : %s);\n", t, t, t, t));
            body.append(String.format("double %s = %s + %s * (%s - %s);\n",
                    v, lit(g.fromValue()), t, lit(g.toValue()), lit(g.fromValue())));
            return v;
        }
        if (df instanceof DensityFunctions.Noise n) {
            NormalNoise nn = n.noise().noise();
            if (nn == null) return "0.0";
            int li = registerLeaf(nn);
            String v = nextVar();
            body.append(String.format(
                    "double %s = leaf_eval(%d, (double)ix * %s, (double)iy * %s, (double)iz * %s, allPerms, allOxys, allAmps, leafParams);\n",
                    v, li, lit(n.xzScale()), lit(n.yScale()), lit(n.xzScale())));
            return v;
        }
        if (df instanceof DensityFunctions.RangeChoice rc) {
            String in = emit(rc.input());
            String a = emit(rc.whenInRange());
            String b = emit(rc.whenOutOfRange());
            String v = nextVar();
            body.append(String.format(
                    "double %s = (%s >= %s && %s < %s) ? %s : %s;\n",
                    v, in, lit(rc.minInclusive()), in, lit(rc.maxExclusive()), a, b));
            return v;
        }
        // MulOrAdd (optimización de las fábricas add/mul): constant OP input.
        // transform(p) = p * argument / p + argument — orden exacto vanilla.
        if (df instanceof DensityFunctions.MulOrAdd moa) {
            String a = emit(moa.input());
            String v = nextVar();
            if (moa.specificType() == DensityFunctions.MulOrAdd.Type.MUL) {
                body.append(String.format("double %s = %s * %s;\n", v, a, lit(moa.argument())));
            } else {
                body.append(String.format("double %s = %s + %s;\n", v, a, lit(moa.argument())));
            }
            return v;
        }
        if (df instanceof DensityFunctions.TwoArgumentSimpleFunction
                && df instanceof DensityFunctions.Ap2 ap) {
            String a = emit(ap.argument1());
            String b = emit(ap.argument2());
            String v = nextVar();
            switch (ap.type()) {
                case ADD -> body.append(String.format("double %s = %s + %s;\n", v, a, b));
                // vanilla: d0==0 ? 0.0 : d0*arg2 — corto-circuito transparente con valores finitos
                case MUL -> body.append(String.format("double %s = %s == 0.0 ? 0.0 : %s * %s;\n", v, a, a, b));
                case MIN -> body.append(String.format("double %s = fmin(%s, %s);\n", v, a, b));
                case MAX -> body.append(String.format("double %s = fmax(%s, %s);\n", v, a, b));
            }
            return v;
        }
        if (df instanceof DensityFunctions.Mapped m) {
            String a = emit(m.input());
            String v = nextVar();
            switch (m.type()) {
                case ABS -> body.append(String.format("double %s = fabs(%s);\n", v, a));
                case SQUARE -> body.append(String.format("double %s = %s * %s;\n", v, a, a));
                case CUBE -> body.append(String.format("double %s = %s * %s * %s;\n", v, a, a, a));
                case HALF_NEGATIVE -> body.append(String.format(
                        "double %s = %s > 0.0 ? %s : %s * 0.5;\n", v, a, a, a));
                case QUARTER_NEGATIVE -> body.append(String.format(
                        "double %s = %s > 0.0 ? %s : %s * 0.25;\n", v, a, a, a));
                case SQUEEZE -> body.append(String.format(
                        "double sq_%s = clamp(%s, -1.0, 1.0); double %s = sq_%s / 2.0 - sq_%s * sq_%s * sq_%s / 24.0;\n",
                        v, a, v, v, v, v, v));
            }
            return v;
        }
        throw new UnsupportedOperationException(
                "G3b-0: nodo no soportado: " + df.getClass().getName()
                        + " (interpolated/caches/splines llegan en G3b-1)");
    }

    private int registerLeaf(NormalNoise nn) {
        try {
            PerlinNoise first = (PerlinNoise) fNNFirst.get(nn);
            PerlinNoise second = (PerlinNoise) fNNSecond.get(nn);
            double vf = (double) fNNValueFactor.get(nn);
            Packed p1 = packPerlin(first);
            Packed p2 = packPerlin(second);

            int off = levelOffset;
            append(p1);
            append(p2);

            leafOrder.add(nn);
            return leafOrder.size() - 1;
        } catch (Throwable t) {
            throw new IllegalStateException("registro hoja", t);
        } finally {
            // valueFactor se guarda al final del registro (ver abajo)
        }
    }

    // valueFactor por hoja se lee en finish() via fNNValueFactor.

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
            return Double.toHexString(d); // hex float C99: round-trip exacto de bits
        }
        throw new IllegalArgumentException("literal no finito");
    }

    private Compiled finish(String expr) {
        double[] leafParams = new double[Math.max(1, leafOrder.size() * LEAF_STRIDE)];
        // valueFactor por hoja (tipo NORMAL ya seteado arriba).
        for (int i = 0; i < leafOrder.size(); i++) {
            try {
                double vf = (double) fNNValueFactor.get(leafOrder.get(i));
                leafParams[i * LEAF_STRIDE + 0] = 1; // tipo NORMAL
                leafParams[i * LEAF_STRIDE + 5] = vf;
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        byte[] perms = concatBytes(permBlobs);
        double[] oxys = concatDoubles(oxyBlobs);
        double[] amps = concatDoubles(ampBlobs);

        // leafParams[base+1]=offset de nivel, [+2]=numLevels del primer stack.
        // Se recalculan aquí porque registerLeaf no conoce offsets finales:
        int cursor = 0;
        for (int i = 0; i < leafOrder.size(); i++) {
            try {
                PerlinNoise first = (PerlinNoise) fNNFirst.get(leafOrder.get(i));
                PerlinNoise second = (PerlinNoise) fNNSecond.get(leafOrder.get(i));
                int nl = levelCount(first);
                leafParams[i * LEAF_STRIDE + 1] = cursor;
                leafParams[i * LEAF_STRIDE + 2] = nl;
                leafParams[i * LEAF_STRIDE + 3] = lowInOf(first);
                leafParams[i * LEAF_STRIDE + 4] = lowValOf(first);
                cursor += nl + levelCount(second);
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }

        String src = KERNEL_TEMPLATE.replace("__BODY__", body.toString())
                .replace("__RESULT__", expr);
        LOGGER.info("[W-GPU dfcl] arbol compilado: hojas={} niveles={} vars={}",
                leafOrder.size(), levelOffset, varIdx);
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

    // ---------- plantilla del kernel ----------
    // __BODY__ = sentencias temporales; __RESULT__ = expresión final.
    // ix/iy/iz = coordenadas de bloque (int).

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

            __BODY__

                out[gid] = __RESULT__;
            }
            """;
}
