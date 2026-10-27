// [DELTA] Organellium (2026-10-18) - Module: worldgen/fastnoise
//
// EVALUADOR PLANO (CPU) DEL ARBOL DE DENSIDAD  -  F1c
//
// POR QUE EXISTE (medido hoy, no opinion)
// ======================================
// 1) `[ProcessCpu]` (cpu del proceso / pared) da **cores_avg = 10,0-10,6 sobre 12 logicos (~86%)**
//    durante el pregen => el regimen del pregen es WORK-LIMITED, no dependency-limited.
// 2) El fill es **~80% de la CPU del proceso** (TOTAL_NS = 75 ms/chunk x 1089 = 81,7 s sobre
//    101,6 s de cpu_s).
// 3) Dentro del fill, la atribucion medida con `organellium.stepwork.fill`:
//      getInterpolatedState (el EVAL) = 36,4%   |  write = 3,3%  |  esquinas = 12,6%
//      updateForZ + loop (iter - eval) = 2,6%   |  finalize = ~1%
// 4) El eval = el recorrido del arbol `finalDensity` POR BLOQUE. El arbol de vanilla
//    (`data/minecraft/worldgen/noise_settings/overworld.json`) tiene **32 nodos** en
//    `final_density` (9 add, 6 mul, 4 min, 2 clamp, 2 range_choice, 2 y_clamped_gradient,
//    2 noise, 1 square, 1 squeeze, 1 max, 1 interpolated, 1 blend_density) + los wrappers que
//    agrega `NoiseChunk.wrap()` => ~40-60 nodos x 98.304 bloques = **3-6 millones de llamadas
//    virtuales por chunk** (~300 ns/bloque = justo los ~27 ms/chunk medidos en el eval).
//
// QUE HACE
// ========
// Recorre el arbol UNA vez (por chunk: el arbol envuelto es por `NoiseChunk`) y emite un programa
// POST-ORDEN sobre un `double[]` de slots: cada nodo ocupa un slot y se evalua una sola vez, en el
// MISMO orden de operaciones que el recorrido recursivo de vanilla => **mismo resultado en punto
// flotante (bit-exacto)**. El switch de opcodes reemplaza el dispatch virtual.
//
// SEGURIDAD (por construccion, no por confianza)
// ==============================================
// - Solo se APLANAN los tipos PUROS cuya formula esta verificada contra el extract: Ap2 (ADD/MUL/
//   MIN/MAX), Clamp, Mapped, MulOrAdd, RangeChoice, YClampedGradient, Constant.
// - TODO lo demas (interpolador, caches, noise, beardifier, blend, spline, lo que agregue otro mod)
//   queda como HOJA: se llama su `compute` original. => la semantica se preserva SIEMPRE.
// - `clamp` y `y_clamped_gradient` delegan en `Mth.clamp`/`Mth.clampedMap` (bit-exacto por
//   construccion, no reimplementado).
// - Los cortocircuitos de vanilla se replican: MUL tiene el chequeo `d0 == 0.0 ? 0.0 : ...` y
//   MIN/MAX comparan contra `argument2.minValue()/maxValue()` ANTES de evaluar. Aca se evalua eager
//   (todos los nodos son funciones puras => el VALOR es identico; lo unico que cambia es cuantas
//   veces se llama un memo, que no tiene efecto observable).
// - Dedup por IDENTIDAD: un subarbol compartido se evalua una sola vez (bonus de rendimiento).
package team.visceral.organellium.worldgen.fastnoise;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

public final class DfCpuProgram {

    private static final int OP_CONST = 0;
    private static final int OP_LEAF = 1;
    private static final int OP_ADD = 2;
    private static final int OP_MUL = 3;
    private static final int OP_MIN = 4;
    private static final int OP_MAX = 5;
    private static final int OP_ABS = 6;
    private static final int OP_SQUARE = 7;
    private static final int OP_CUBE = 8;
    private static final int OP_HALF_NEG = 9;
    private static final int OP_QUARTER_NEG = 10;
    private static final int OP_SQUEEZE = 11;
    private static final int OP_CLAMP = 12;
    private static final int OP_RANGE = 13;
    private static final int OP_YGRAD = 14;
    private static final int OP_MULC = 15;
    private static final int OP_ADDC = 16;

    private final int[] op;
    private final int[] argA;
    private final int[] argB;
    private final int[] argC;
    /** 4 constantes por nodo (k[4*i .. 4*i+3]) para no tener 4 arrays. */
    private final double[] k;
    private final DensityFunction[] leaves;
    private final int root;
    private final int nodeCount;

    private DfCpuProgram(int[] op, int[] argA, int[] argB, int[] argC, double[] k,
                         DensityFunction[] leaves, int root) {
        this.op = op;
        this.argA = argA;
        this.argB = argB;
        this.argC = argC;
        this.k = k;
        this.leaves = leaves;
        this.root = root;
        this.nodeCount = op.length;
    }

    public int nodeCount() {
        return nodeCount;
    }

    public int leafCount() {
        return leaves.length;
    }

    /** Builder: post-orden, dedup por identidad. */
    private static final class Builder {
        final List<Integer> ops = new ArrayList<>();
        final List<Integer> as = new ArrayList<>();
        final List<Integer> bs = new ArrayList<>();
        final List<Integer> cs = new ArrayList<>();
        final List<Double> ks = new ArrayList<>();
        final List<DensityFunction> leaves = new ArrayList<>();
        final IdentityHashMap<DensityFunction, Integer> memo = new IdentityHashMap<>();

        int add(int op, int a, int b, int c, double k0, double k1, double k2, double k3) {
            ops.add(op);
            as.add(a);
            bs.add(b);
            cs.add(c);
            ks.add(k0);
            ks.add(k1);
            ks.add(k2);
            ks.add(k3);
            return ops.size() - 1;
        }

        int emit(DensityFunction df) {
            Integer cached = memo.get(df);
            if (cached != null) {
                return cached;
            }
            int idx;
            if (df instanceof DensityFunctions.Constant cnst) {
                idx = add(OP_CONST, -1, -1, -1, cnst.value(), 0, 0, 0);
            } else if (df instanceof DensityFunctions.Ap2 ap) {
                int a = emit(ap.argument1());
                int b = emit(ap.argument2());
                idx = switch (ap.type()) {
                    case ADD -> add(OP_ADD, a, b, -1, 0, 0, 0, 0);
                    case MUL -> add(OP_MUL, a, b, -1, 0, 0, 0, 0);
                    case MIN -> add(OP_MIN, a, b, -1, ap.argument2().minValue(), 0, 0, 0);
                    case MAX -> add(OP_MAX, a, b, -1, ap.argument2().maxValue(), 0, 0, 0);
                };
            } else if (df instanceof DensityFunctions.Clamp cl) {
                int a = emit(cl.input());
                idx = add(OP_CLAMP, a, -1, -1, cl.minValue(), cl.maxValue(), 0, 0);
            } else if (df instanceof DensityFunctions.Mapped mp) {
                int a = emit(mp.input());
                int op = switch (mp.type()) {
                    case ABS -> OP_ABS;
                    case SQUARE -> OP_SQUARE;
                    case CUBE -> OP_CUBE;
                    case HALF_NEGATIVE -> OP_HALF_NEG;
                    case QUARTER_NEGATIVE -> OP_QUARTER_NEG;
                    case SQUEEZE -> OP_SQUEEZE;
                };
                idx = add(op, a, -1, -1, 0, 0, 0, 0);
            } else if (df instanceof DensityFunctions.MulOrAdd moa) {
                int a = emit(moa.input());
                idx = moa.specificType() == DensityFunctions.MulOrAdd.Type.MUL
                        ? add(OP_MULC, a, -1, -1, moa.argument(), 0, 0, 0)
                        : add(OP_ADDC, a, -1, -1, moa.argument(), 0, 0, 0);
            } else if (df instanceof DensityFunctions.RangeChoice rc) {
                int a = emit(rc.input());
                int b = emit(rc.whenInRange());
                int c = emit(rc.whenOutOfRange());
                idx = add(OP_RANGE, a, b, c, rc.minInclusive(), rc.maxExclusive(), 0, 0);
            } else if (df instanceof DensityFunctions.YClampedGradient g) {
                idx = add(OP_YGRAD, -1, -1, -1, g.fromY(), g.toY(), g.fromValue(), g.toValue());
            } else {
                // HOJA: se llama su compute() original. Cubre interpolador, caches, noise, beardifier,
                // blend, spline y cualquier tipo que agregue otro mod.
                // OJO: el indice de hoja va en `a` porque `leaves` es una lista COMPACTA (no comparte
                // indice con los nodos). Usar `i` como indice de hoja fue el bug del primer intento:
                // ArrayIndexOutOfBoundsException (Index 6 out of bounds for length 3).
                idx = add(OP_LEAF, leaves.size(), -1, -1, 0, 0, 0, 0);
                leaves.add(df);
            }
            memo.put(df, idx);
            return idx;
        }
    }

    /** Compila el arbol. Devuelve null si no hay nada que ganar (0 o 1 nodos). */
    public static DfCpuProgram compile(DensityFunction root) {
        Builder b = new Builder();
        int r = b.emit(root);
        if (b.ops.size() <= 1) {
            return null;
        }
        int n = b.ops.size();
        int[] op = new int[n];
        int[] a = new int[n];
        int[] bb = new int[n];
        int[] c = new int[n];
        double[] k = new double[n * 4];
        for (int i = 0; i < n; i++) {
            op[i] = b.ops.get(i);
            a[i] = b.as.get(i);
            bb[i] = b.bs.get(i);
            c[i] = b.cs.get(i);
            k[i * 4] = b.ks.get(i * 4);
            k[i * 4 + 1] = b.ks.get(i * 4 + 1);
            k[i * 4 + 2] = b.ks.get(i * 4 + 2);
            k[i * 4 + 3] = b.ks.get(i * 4 + 3);
        }
        return new DfCpuProgram(op, a, bb, c, k, b.leaves.toArray(new DensityFunction[0]), r);
    }

    /** Scratch por hilo (el fill corre en los workers del pool: sin allocar por bloque). */
    public static double[] newScratch(int nodeCount) {
        return new double[nodeCount];
    }

    /**
     * Evalua el programa. `slots` debe tener al menos `nodeCount()` doubles (ver newScratch).
     * Se reutiliza entre llamadas: cada nodo escribe su slot antes de que nadie lo lea (post-orden).
     */
    public double eval(DensityFunction.FunctionContext ctx, double[] slots) {
        final int[] op = this.op;
        final int[] a = this.argA;
        final int[] b = this.argB;
        final int[] c = this.argC;
        final double[] k = this.k;
        final DensityFunction[] leaves = this.leaves;
        for (int i = 0; i < op.length; i++) {
            int kk = i << 2;
            switch (op[i]) {
                case OP_CONST -> slots[i] = k[kk];
                case OP_LEAF -> slots[i] = leaves[a[i]].compute(ctx);
                case OP_ADD -> slots[i] = slots[a[i]] + slots[b[i]];
                // El chequeo de cero es de vanilla (Ap2.MUL) y se replica exacto.
                case OP_MUL -> {
                    double d0 = slots[a[i]];
                    slots[i] = d0 == 0.0 ? 0.0 : d0 * slots[b[i]];
                }
                case OP_MIN -> {
                    double d0 = slots[a[i]];
                    slots[i] = d0 < k[kk] ? d0 : Math.min(d0, slots[b[i]]);
                }
                case OP_MAX -> {
                    double d0 = slots[a[i]];
                    slots[i] = d0 > k[kk] ? d0 : Math.max(d0, slots[b[i]]);
                }
                case OP_ABS -> slots[i] = Math.abs(slots[a[i]]);
                case OP_SQUARE -> {
                    double d0 = slots[a[i]];
                    slots[i] = d0 * d0;
                }
                case OP_CUBE -> {
                    double d0 = slots[a[i]];
                    slots[i] = d0 * d0 * d0;
                }
                case OP_HALF_NEG -> {
                    double d0 = slots[a[i]];
                    slots[i] = d0 > 0.0 ? d0 : d0 * 0.5;
                }
                case OP_QUARTER_NEG -> {
                    double d0 = slots[a[i]];
                    slots[i] = d0 > 0.0 ? d0 : d0 * 0.25;
                }
                case OP_SQUEEZE -> {
                    double d0 = Mth.clamp(slots[a[i]], -1.0, 1.0);
                    slots[i] = d0 / 2.0 - d0 * d0 * d0 / 24.0;
                }
                case OP_CLAMP -> slots[i] = Mth.clamp(slots[a[i]], k[kk], k[kk + 1]);
                case OP_RANGE -> {
                    double d0 = slots[a[i]];
                    slots[i] = d0 >= k[kk] && d0 < k[kk + 1] ? slots[b[i]] : slots[c[i]];
                }
                case OP_YGRAD -> slots[i] = Mth.clampedMap((double) ctx.blockY(), k[kk], k[kk + 1],
                        k[kk + 2], k[kk + 3]);
                case OP_MULC -> slots[i] = slots[a[i]] * k[kk];
                case OP_ADDC -> slots[i] = slots[a[i]] + k[kk];
                default -> slots[i] = 0.0;
            }
        }
        return slots[root];
    }
}
