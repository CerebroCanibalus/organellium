package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.WeirdScaledSampler} (1.21.1) — the
 * "spaghetti" sampler of the overworld weirdness. Verified against bytecode
 * 2026-08-12: d = rarityValueMapper.mapper(input);
 * {@code transform = abs(noise.getValue(blockX/d, blockY/d, blockZ/d)) * d}.
 */
// [DELTA] — F8.1: WeirdScaledSampler del AST de DFs.
public final class WeirdScaledSampler implements TransformerWithContext {

    public enum RarityValueMapper {
        TYPE1("type_1", QuantizedSpaghettiRarity::getSpaghettiRarity3D, 2.0),
        TYPE2("type_2", QuantizedSpaghettiRarity::getSphaghettiRarity2D, 3.0);

        private final String name;
        private final java.util.function.DoubleUnaryOperator mapper;
        private final double maxRarity;

        RarityValueMapper(String name, java.util.function.DoubleUnaryOperator mapper, double maxRarity) {
            this.name = name;
            this.mapper = mapper;
            this.maxRarity = maxRarity;
        }

        public String getSerializedName() {
            return name;
        }

        public double apply(double value) {
            return mapper.applyAsDouble(value);
        }

        public double maxRarity() {
            return maxRarity;
        }
    }

    private final DensityFunction input;
    private final NoiseHolder noise;
    private final RarityValueMapper rarityValueMapper;

    public WeirdScaledSampler(DensityFunction input, NoiseHolder noise, RarityValueMapper rarityValueMapper) {
        this.input = input;
        this.noise = noise;
        this.rarityValueMapper = rarityValueMapper;
    }

    @Override
    public double transform(FunctionContext context, double value) {
        double d = rarityValueMapper.apply(value);
        return Math.abs(noise.getValue(context.blockX() / d, context.blockY() / d, context.blockZ() / d)) * d;
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return new WeirdScaledSampler(input.mapAll(visitor), visitor.visitNoise(noise), rarityValueMapper);
    }

    @Override
    public DensityFunction input() {
        return input;
    }

    @Override
    public double minValue() {
        return Double.NEGATIVE_INFINITY;
    }

    @Override
    public double maxValue() {
        return Double.POSITIVE_INFINITY;
    }

    public NoiseHolder noise() {
        return noise;
    }

    public RarityValueMapper rarityValueMapper() {
        return rarityValueMapper;
    }
}
