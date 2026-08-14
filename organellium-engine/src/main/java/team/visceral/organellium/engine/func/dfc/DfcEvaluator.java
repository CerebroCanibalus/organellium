package team.visceral.organellium.engine.func.dfc;

import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.Mth;
import team.visceral.organellium.engine.func.node.Ap2;
import team.visceral.organellium.engine.func.node.BlendAlpha;
import team.visceral.organellium.engine.func.node.BlendOffset;
import team.visceral.organellium.engine.func.node.Clamp;
import team.visceral.organellium.engine.func.node.Constant;
import team.visceral.organellium.engine.func.node.Mapped;
import team.visceral.organellium.engine.func.node.Marker;
import team.visceral.organellium.engine.func.node.MulOrAdd;
import team.visceral.organellium.engine.func.node.TwoArgumentSimpleFunction;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/**
 * DFC evalMulti (batch SoA) — compiles a {@link DensityFunction} AST into a
 * linear plan of array operations over reusable slots.
 *
 * <p>Why it wins (8.1 plan):</p>
 * <ul>
 *   <li><b>No recursion</b> — the tree is flattened once into a wavefront plan
 *       (post-order); evaluation is a straight loop over ops.</li>
 *   <li><b>Zero allocation per call</b> — the caller owns the slot buffer;
 *       slot reuse is computed at compile time (liveness: a slot is freed after
 *       its last read and reused).</li>
 *   <li><b>SoA + auto-vectorization</b> — pure nodes (Constant/Mapped/Clamp/
 *       Ap2/MulOrAdd/blends) execute as tight loops over double arrays; the JIT
 *       can vectorize them (Superword). Context-dependent nodes (Noise,
 *       ShiftedNoise, RangeChoice, Spline, …) delegate to their own
 *       {@code fillArray} (per-point compute by nature).</li>
 *   <li>Results are <b>bit-identical</b> to recursive {@code fillArray} (same
 *       operations, same order).</li>
 * </ul>
 */
// [DELTA] — F8.1: DFC evalMulti (evaluador batch SoA del motor funcional).
public final class DfcEvaluator {

    private final DfOp[] ops;
    private final int slotCount;
    private final int outSlot;

    private DfcEvaluator(DfOp[] ops, int slotCount, int outSlot) {
        this.ops = ops;
        this.slotCount = slotCount;
        this.outSlot = outSlot;
    }

    /** Compile the AST into a linear plan. */
    public static DfcEvaluator compile(DensityFunction root) {
        List<DfOp> ops = new ArrayList<>();
        int[] nextSlot = {0};
        int outSlot = emit(root, ops, nextSlot, new int[]{0}, new ArrayDeque<>());
        return new DfcEvaluator(ops.toArray(new DfOp[0]), nextSlot[0], outSlot);
    }

    /** Emit the op for {@code node} into its slot; returns the slot index. */
    private static int emit(DensityFunction node, List<DfOp> ops, int[] nextSlot,
                            int[] refs, Deque<Integer> free) {
        // pure (context-free) nodes — array ops
        if (node instanceof Constant c) {
            int slot = alloc(nextSlot, free);
            ops.add(new ConstOp(c.value(), slot));
            return slot;
        }
        if (node instanceof Mapped m) {
            int input = emit(m.input(), ops, nextSlot, refs, free);
            int slot = alloc(nextSlot, free);
            ops.add(new MappedOp(m.type(), input, slot));
            release(input, free);
            return slot;
        }
        if (node instanceof Clamp cl) {
            int input = emit(cl.input(), ops, nextSlot, refs, free);
            int slot = alloc(nextSlot, free);
            ops.add(new ClampOp(cl.minValue(), cl.maxValue(), input, slot));
            release(input, free);
            return slot;
        }
        if (node instanceof Ap2 ap) {
            int a = emit(ap.argument1(), ops, nextSlot, refs, free);
            int b = emit(ap.argument2(), ops, nextSlot, refs, free);
            int slot = alloc(nextSlot, free);
            ops.add(new Ap2Op(ap.type(), a, b, slot));
            release(a, free);
            release(b, free);
            return slot;
        }
        if (node instanceof MulOrAdd moa) {
            int input = emit(moa.input(), ops, nextSlot, refs, free);
            int slot = alloc(nextSlot, free);
            ops.add(new MulOrAddOp(moa.specificType(), moa.argument(), input, slot));
            release(input, free);
            return slot;
        }
        if (node instanceof BlendAlpha) {
            int slot = alloc(nextSlot, free);
            ops.add(new ConstOp(1.0, slot));
            return slot;
        }
        if (node instanceof BlendOffset) {
            int slot = alloc(nextSlot, free);
            ops.add(new ConstOp(0.0, slot));
            return slot;
        }
        if (node instanceof Marker marker) {
            // markers delegate — no extra slot
            return emit(marker.wrapped(), ops, nextSlot, refs, free);
        }
        // context-dependent — delegate to the node's own fillArray
        int slot = alloc(nextSlot, free);
        ops.add(new DelegOp(node, slot));
        return slot;
    }

    private static int alloc(int[] nextSlot, Deque<Integer> free) {
        if (!free.isEmpty()) {
            return free.pop();
        }
        return nextSlot[0]++;
    }

    private static void release(int slot, Deque<Integer> free) {
        free.push(slot);
    }

    /** Evaluate the plan into {@code out} (length = batch size). The caller
     *  provides the slot buffer (must have {@link #slotCount()} arrays of the
     *  same length). */
    public void evaluate(double[] out, DensityFunction.ContextProvider provider, double[][] slots) {
        for (DfOp op : ops) {
            op.execute(slots, out, provider);
        }
        // The root op writes directly into its slot; copy to out.
        System.arraycopy(slots[outSlot], 0, out, 0, out.length);
    }

    /** Convenience: allocate a fresh slot buffer. */
    public double[][] newSlotBuffer(int batchSize) {
        double[][] slots = new double[slotCount][batchSize];
        return slots;
    }

    public int slotCount() {
        return slotCount;
    }

    public int opCount() {
        return ops.length;
    }

    private interface DfOp {
        void execute(double[][] slots, double[] out, DensityFunction.ContextProvider provider);
    }

    private record ConstOp(double value, int dest) implements DfOp {
        @Override
        public void execute(double[][] slots, double[] out, DensityFunction.ContextProvider provider) {
            Arrays.fill(slots[dest], value);
        }
    }

    private record MappedOp(Mapped.Type type, int input, int dest) implements DfOp {
        @Override
        public void execute(double[][] slots, double[] out, DensityFunction.ContextProvider provider) {
            double[] src = slots[input];
            double[] dst = slots[dest];
            for (int i = 0; i < dst.length; i++) {
                dst[i] = transform(type, src[i]);
            }
        }

        private static double transform(Mapped.Type type, double v) {
            return switch (type) {
                case ABS -> Math.abs(v);
                case SQUARE -> v * v;
                case CUBE -> v * v * v;
                case HALF_NEGATIVE -> v > 0.0 ? v : v * 0.5;
                case QUARTER_NEGATIVE -> v > 0.0 ? v : v * 0.25;
                case SQUEEZE -> {
                    double d = Mth.clamp(v, -1.0, 1.0);
                    yield d / 2.0 - d * d * d / 24.0;
                }
            };
        }
    }

    private record ClampOp(double min, double max, int input, int dest) implements DfOp {
        @Override
        public void execute(double[][] slots, double[] out, DensityFunction.ContextProvider provider) {
            double[] src = slots[input];
            double[] dst = slots[dest];
            for (int i = 0; i < dst.length; i++) {
                dst[i] = Mth.clamp(src[i], min, max);
            }
        }
    }

    private record Ap2Op(TwoArgumentSimpleFunction.Type type, int a, int b, int dest) implements DfOp {
        @Override
        public void execute(double[][] slots, double[] out, DensityFunction.ContextProvider provider) {
            double[] srcA = slots[a];
            double[] srcB = slots[b];
            double[] dst = slots[dest];
            for (int i = 0; i < dst.length; i++) {
                dst[i] = switch (type) {
                    case ADD -> srcA[i] + srcB[i];
                    case MUL -> srcA[i] * srcB[i];
                    case MIN -> Math.min(srcA[i], srcB[i]);
                    case MAX -> Math.max(srcA[i], srcB[i]);
                };
            }
        }
    }

    private record MulOrAddOp(MulOrAdd.Type type, double argument, int input, int dest) implements DfOp {
        @Override
        public void execute(double[][] slots, double[] out, DensityFunction.ContextProvider provider) {
            double[] src = slots[input];
            double[] dst = slots[dest];
            if (type == MulOrAdd.Type.MUL) {
                for (int i = 0; i < dst.length; i++) {
                    dst[i] = src[i] * argument;
                }
            } else {
                for (int i = 0; i < dst.length; i++) {
                    dst[i] = src[i] + argument;
                }
            }
        }
    }

    private record DelegOp(DensityFunction node, int dest) implements DfOp {
        @Override
        public void execute(double[][] slots, double[] out, DensityFunction.ContextProvider provider) {
            node.fillArray(slots[dest], provider);
        }
    }
}
