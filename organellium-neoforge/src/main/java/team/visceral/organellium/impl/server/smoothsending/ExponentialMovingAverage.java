// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.smoothsending;

/**
 * Exponential moving average with asymmetric rise/fall time constants.
 * Adapted from C2ME (Ishland, MIT) which itself adapts from the Linux kernel loadavg.
 *
 * <p>Rise is slow (τ=10s) to avoid overshooting when chunks accumulate;
 * fall is fast (τ=4s) to quickly reduce sending rate when the queue drains.</p>
 */
public final class ExponentialMovingAverage {

    private final double expRise;
    private final double expFall;
    private double value = 0.0;

    /**
     * @param tickSeconds    interval between updates (1/20 for 20 TPS)
     * @param tauRiseSeconds time constant for rising (slow = smooth ramp-up)
     * @param tauFallSeconds time constant for falling (fast = quick ramp-down)
     */
    public ExponentialMovingAverage(double tickSeconds, double tauRiseSeconds, double tauFallSeconds) {
        this.expRise = 1.0 / Math.exp(tickSeconds / tauRiseSeconds);
        this.expFall = 1.0 / Math.exp(tickSeconds / tauFallSeconds);
    }

    public double onTick(double sample) {
        double coeff = sample > value ? expRise : expFall;
        value = value * coeff + sample * (1.0 - coeff);
        return value;
    }

    public double getCurrent() {
        return value;
    }

    public void reset() {
        value = 0.0;
    }
}
