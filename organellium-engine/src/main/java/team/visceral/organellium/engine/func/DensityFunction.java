package team.visceral.organellium.engine.func;

import team.visceral.organellium.engine.func.node.Mapped;
import team.visceral.organellium.engine.synth.NormalNoise;

/**
 * Port of MC's {@code DensityFunction} interface (1.21.1) — the AST node
 * root of the functional worldgen engine.
 *
 * <p>Verified against bytecode (2026-08-12): compute(ctx), fillArray (array
 * batch — the vectorization entry point), mapAll(visitor), minValue/maxValue,
 * plus the default transformers (clamp/abs/square/cube/halfNegative/
 * quarterNegative/squeeze). Codecs are NOT ported (the bridge converts the
 * vanilla router directly, no JSON round-trip).</p>
 */
// [DELTA] — F8.1: interfaz DensityFunction de MC portada.
public interface DensityFunction {

    double compute(FunctionContext context);

    void fillArray(double[] array, ContextProvider provider);

    DensityFunction mapAll(Visitor visitor);

    double minValue();

    double maxValue();

    default DensityFunction clamp(double min, double max) {
        return DensityFunctions.clamp(this, min, max);
    }

    default DensityFunction abs() {
        return DensityFunctions.map(this, Mapped.Type.ABS);
    }

    default DensityFunction square() {
        return DensityFunctions.map(this, Mapped.Type.SQUARE);
    }

    default DensityFunction cube() {
        return DensityFunctions.map(this, Mapped.Type.CUBE);
    }

    default DensityFunction halfNegative() {
        return DensityFunctions.map(this, Mapped.Type.HALF_NEGATIVE);
    }

    default DensityFunction quarterNegative() {
        return DensityFunctions.map(this, Mapped.Type.QUARTER_NEGATIVE);
    }

    default DensityFunction squeeze() {
        return DensityFunctions.map(this, Mapped.Type.SQUEEZE);
    }

    /** MC {@code FunctionContext} — the point being sampled. */
    interface FunctionContext {
        int blockX();

        int blockY();

        int blockZ();

        default Blender getBlender() {
            return Blender.empty();
        }
    }

    /** MC {@code Visitor} — for mapAll. */
    interface Visitor {
        DensityFunction apply(DensityFunction densityFunction);

        default NoiseHolder visitNoise(NoiseHolder holder) {
            return holder;
        }
    }

    /** MC {@code ContextProvider} — per-index context for fillArray. */
    interface ContextProvider {
        FunctionContext forIndex(int index);

        default void fillAllDirectly(double[] array, DensityFunction df) {
            for (int i = 0; i < array.length; i++) {
                array[i] = df.compute(forIndex(i));
            }
        }
    }

    /** MC {@code SinglePointContext} — fixed point context (records). */
    record SinglePointContext(int blockX, int blockY, int blockZ) implements FunctionContext {
    }

    /**
     * F8.4.A — mutable variant of SinglePointContext to avoid allocation per adapter call.
     * Thread-UNSAFE: use only in single-threaded fill paths (EngineChunkFiller).
     */
    final class MutableFunctionContext implements FunctionContext {
        private int blockX, blockY, blockZ;
        public MutableFunctionContext(int x, int y, int z) { this.blockX = x; this.blockY = y; this.blockZ = z; }
        public void setX(int x) { this.blockX = x; }
        public void setY(int y) { this.blockY = y; }
        public void setZ(int z) { this.blockZ = z; }
        public MutableFunctionContext setXYZ(int x, int y, int z) { this.blockX = x; this.blockY = y; this.blockZ = z; return this; }
        @Override public int blockX() { return blockX; }
        @Override public int blockY() { return blockY; }
        @Override public int blockZ() { return blockZ; }
    }

    /** MC {@code NoiseHolder} — the lazily-built NormalNoise of a noise node. */
    final class NoiseHolder {
        private final NormalNoise.NoiseParameters noiseData;
        private final NormalNoise noise;

        public NoiseHolder(NormalNoise.NoiseParameters noiseData) {
            this(noiseData, null);
        }

        public NoiseHolder(NormalNoise.NoiseParameters noiseData, NormalNoise noise) {
            this.noiseData = noiseData;
            this.noise = noise;
        }

        /** MC {@code getValue(x,y,z)} — null noise reads 0. */
        public double getValue(double x, double y, double z) {
            return noise == null ? 0.0 : noise.getValue(x, y, z);
        }

        /** MC {@code maxValue()} — null noise reads 2.0 (the unit bound). */
        public double maxValue() {
            return noise == null ? 2.0 : noise.maxValue();
        }

        public NormalNoise.NoiseParameters noiseData() {
            return noiseData;
        }

        public NormalNoise noise() {
            return noise;
        }
    }

    /** MC {@code SimpleFunction} — fillArray/mapAll defaults (leaf nodes). */
    interface SimpleFunction extends DensityFunction {
        @Override
        default void fillArray(double[] array, ContextProvider provider) {
            for (int i = 0; i < array.length; i++) {
                array[i] = compute(provider.forIndex(i));
            }
        }

        @Override
        default DensityFunction mapAll(Visitor visitor) {
            return visitor.apply(this);
        }
    }
}
