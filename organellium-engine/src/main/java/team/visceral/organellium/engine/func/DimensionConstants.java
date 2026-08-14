package team.visceral.organellium.engine.func;

/**
 * Port of MC's {@code DimensionType} Y-coordinate constants (1.21.1),
 * verified against bytecode 2026-08-13:
 * <pre>
 *   BITS_FOR_Y = BlockPos.PACKED_Y_LENGTH = 64 - 26 - 26 = 12
 *   Y_SIZE     = (1 &lt;&lt; 12) - 32           = 4064
 *   MAX_Y      = (Y_SIZE &gt;&gt; 1) - 1        = 2031
 *   MIN_Y      = MAX_Y - Y_SIZE + 1       = -2032
 *   WAY_ABOVE_MAX_Y = MAX_Y &lt;&lt; 4          = 32496
 *   WAY_BELOW_MIN_Y = MIN_Y &lt;&lt; 4          = -32512
 * </pre>
 * These are the world-format limits, not the overworld's configured
 * {@code minY/height} (which for the vanilla overworld is -64/384).
 */
// [DELTA] — F8.1-bis: constantes de dimensión del motor funcional.
public final class DimensionConstants {

    private DimensionConstants() {
    }

    public static final int BITS_FOR_Y = 12;
    public static final int Y_SIZE = 4064;
    public static final int MAX_Y = 2031;
    public static final int MIN_Y = -2032;
    public static final int WAY_ABOVE_MAX_Y = 32496;
    public static final int WAY_BELOW_MIN_Y = -32512;
}
