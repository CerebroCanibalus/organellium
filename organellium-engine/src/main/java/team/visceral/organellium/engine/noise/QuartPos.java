package team.visceral.organellium.engine.noise;

/**
 * Port of MC's {@code net.minecraft.core.QuartPos} (1.21.1) - the 1/4-block
 * grid used by the noise mesh (a quart = 4 blocks = one cell of the XZ mesh).
 */
// [DELTA] - F8.1: QuartPos del motor funcional.
public final class QuartPos {
    public static final int SECTION_TO_QUARTS = 4;

    private QuartPos() {
    }

    /** MC {@code fromBlock(b)} = {@code b >> 2} (floor division by 4). */
    public static int fromBlock(int block) {
        return block >> 2;
    }

    /** MC {@code toBlock(q)} = {@code q << 2}. */
    public static int toBlock(int quart) {
        return quart << 2;
    }

    /** MC {@code fromSection(section)} = {@code section << 2}. */
    public static int fromSection(int section) {
        return section << 2;
    }
}
