package team.visceral.organellium.engine.func.node;

/**
 * Port of MC's {@code NoiseRouterData.QuantizedSpaghettiRarity} (1.21.1) — the
 * rarity quantizers used by {@link WeirdScaledSampler}. Verified against
 * bytecode 2026-08-12: piecewise constants over the input value.
 */
// [DELTA] — F8.1: QuantizedSpaghettiRarity de MC portado.
public final class QuantizedSpaghettiRarity {

    private QuantizedSpaghettiRarity() {
    }

    public static double getSphaghettiRarity2D(double value) {
        if (value < -0.75) {
            return 0.5;
        } else if (value < -0.5) {
            return 0.75;
        } else if (value < 0.5) {
            return 1.0;
        } else if (value < 0.75) {
            return 2.0;
        }
        return 3.0;
    }

    public static double getSpaghettiRarity3D(double value) {
        if (value < -0.5) {
            return 0.75;
        } else if (value < 0.0) {
            return 1.0;
        } else if (value < 0.5) {
            return 1.5;
        }
        return 2.0;
    }
}
