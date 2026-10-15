// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.common.util;

import net.minecraft.util.Mth;

/**
 * Internal copy of {@link team.visceral.organellium.api.util.NormI8} used by
 * {@link team.visceral.organellium.common.math.MatrixHelperInternal} and other internal classes.
 */
public final class NormI8Internal {
    private static final int X_COMPONENT_OFFSET = 0;
    private static final int Y_COMPONENT_OFFSET = 8;
    private static final int Z_COMPONENT_OFFSET = 16;
    private static final float COMPONENT_RANGE = 127.0f;
    private static final float NORM = 1.0f / COMPONENT_RANGE;

    public static int pack(float x, float y, float z) {
        int normX = encode(x);
        int normY = encode(y);
        int normZ = encode(z);
        return (normZ << Z_COMPONENT_OFFSET) | (normY << Y_COMPONENT_OFFSET) | (normX << X_COMPONENT_OFFSET);
    }

    private static int encode(float comp) {
        return ((int) (Mth.clamp(comp, -1.0F, 1.0F) * COMPONENT_RANGE) & 255);
    }

    public static float unpackX(int norm) {
        return ((byte) ((norm >> X_COMPONENT_OFFSET) & 0xFF)) * NORM;
    }

    public static float unpackY(int norm) {
        return ((byte) ((norm >> Y_COMPONENT_OFFSET) & 0xFF)) * NORM;
    }

    public static float unpackZ(int norm) {
        return ((byte) ((norm >> Z_COMPONENT_OFFSET) & 0xFF)) * NORM;
    }

    private NormI8Internal() {
    }
}
