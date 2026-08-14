package team.visceral.organellium.engine.noise;

/**
 * Port of MC's {@code NoiseSettings} record (1.21.1) - the chunk noise mesh
 * parameters. No codec (the bridge converts datapack JSON directly).
 *
 * <p>Overworld: create(-64, 384, 1, 2) - cellWidth = 4, cellHeight = 8.</p>
 */
// [DELTA] - F8.1: NoiseSettings del motor funcional.
public record NoiseSettings(int minY, int height, int noiseSizeHorizontal, int noiseSizeVertical) {
    /** Overworld (cellWidth=4, cellHeight=8). */
    public static final NoiseSettings OVERWORLD_NOISE_SETTINGS = create(-64, 384, 1, 2);
    /** Nether (cellWidth=4, cellHeight=8). */
    public static final NoiseSettings NETHER_NOISE_SETTINGS = create(0, 128, 1, 2);
    /** End (cellWidth=8, cellHeight=4). */
    public static final NoiseSettings END_NOISE_SETTINGS = create(0, 128, 2, 1);
    /** Caves (cellWidth=4, cellHeight=8). */
    public static final NoiseSettings CAVES_NOISE_SETTINGS = create(-64, 192, 1, 2);

    /** MC {@code create(minY, height, sizeHorizontal, sizeVertical)}. */
    public static NoiseSettings create(int minY, int height, int noiseSizeHorizontal, int noiseSizeVertical) {
        return new NoiseSettings(minY, height, noiseSizeHorizontal, noiseSizeVertical);
    }

    /** MC {@code getCellHeight()} = {@code noiseSizeVertical * 4}. */
    public int getCellHeight() {
        return QuartPos.toBlock(this.noiseSizeVertical());
    }

    /** MC {@code getCellWidth()} = {@code noiseSizeHorizontal * 4}. */
    public int getCellWidth() {
        return QuartPos.toBlock(this.noiseSizeHorizontal());
    }
}
