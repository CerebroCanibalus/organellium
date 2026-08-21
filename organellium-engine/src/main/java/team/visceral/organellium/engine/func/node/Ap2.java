package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.Ap2} (1.21.1) — the concrete binary
 * node. Verified against bytecode 2026-08-12: compute applies the type op to
 * the two arguments; bounds come from {@link TwoArgumentSimpleFunction#create}.
 */
// [DELTA] — F8.1: Ap2 del AST de DFs.
public final class Ap2 implements TwoArgumentSimpleFunction {

    private final Type type;
    private final DensityFunction argument1;
    private final DensityFunction argument2;
    private final double minValue;
    private final double maxValue;

    Ap2(Type type, DensityFunction argument1, DensityFunction argument2, double minValue, double maxValue) {
        this.type = type;
        this.argument1 = argument1;
        this.argument2 = argument2;
        this.minValue = minValue;
        this.maxValue = maxValue;
    }

    @Override
    public double compute(FunctionContext context) {
        double a = argument1.compute(context);
        double b = argument2.compute(context);
        return switch (type) {
            case ADD -> a + b;
            case MUL -> a * b;
            case MIN -> Math.min(a, b);
            case MAX -> Math.max(a, b);
        };
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        long t0 = System.nanoTime();
        double[] a = new double[array.length];
        double[] b = new double[array.length];
        long t1 = System.nanoTime();
        
        // Log the exact class of argument1 for debugging
        if (ap2FillArrayLogged < 5) {
            System.out.println("[Ap2] arg1 class: " + argument1.getClass().getName());
            System.out.println("[Ap2] arg2 class: " + argument2.getClass().getName());
        }
        
        argument1.fillArray(a, provider);
        long t2 = System.nanoTime();
        argument2.fillArray(b, provider);
        long t3 = System.nanoTime();
        for (int i = 0; i < array.length; i++) {
            array[i] = switch (type) {
                case ADD -> a[i] + b[i];
                case MUL -> a[i] * b[i];
                case MIN -> Math.min(a[i], b[i]);
                case MAX -> Math.max(a[i], b[i]);
            };
        }
        long t4 = System.nanoTime();
        
        // Accumulate for aggregate reporting
        ap2FillArrayTotalNs += (t4 - t0);
        ap2FillArrayAllocNs += (t1 - t0);
        ap2FillArrayArg1Ns += (t2 - t1);
        ap2FillArrayArg2Ns += (t3 - t2);
        ap2FillArrayCombineNs += (t4 - t3);
        ap2FillArrayCalls++;
        
        // Log first 3 calls
        if (ap2FillArrayLogged < 3) {
            System.out.println("[Ap2] fillArray call#" + ap2FillArrayLogged + 
                ": total=" + ((t4 - t0) / 1e6) + "ms" +
                " alloc=" + ((t1 - t0) / 1e6) + "ms" +
                " arg1(" + argument1.getClass().getSimpleName() + ")=" + ((t2 - t1) / 1e6) + "ms" +
                " arg2(" + argument2.getClass().getSimpleName() + ")=" + ((t3 - t2) / 1e6) + "ms" +
                " combine=" + ((t4 - t3) / 1e6) + "ms" +
                " len=" + array.length);
            ap2FillArrayLogged++;
        }
    }
    
    // F8.4.D.1 DEEP DEBUG: aggregate counters for Ap2.fillArray
    public static long ap2FillArrayTotalNs = 0;
    public static long ap2FillArrayAllocNs = 0;
    public static long ap2FillArrayArg1Ns = 0;
    public static long ap2FillArrayArg2Ns = 0;
    public static long ap2FillArrayCombineNs = 0;
    public static long ap2FillArrayCalls = 0;
    private static int ap2FillArrayLogged = 0;

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return TwoArgumentSimpleFunction.create(type, argument1.mapAll(visitor), argument2.mapAll(visitor));
    }

    @Override
    public Type type() {
        return type;
    }

    @Override
    public DensityFunction argument1() {
        return argument1;
    }

    @Override
    public DensityFunction argument2() {
        return argument2;
    }

    @Override
    public double minValue() {
        return minValue;
    }

    @Override
    public double maxValue() {
        return maxValue;
    }
}
