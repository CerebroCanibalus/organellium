// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.model.quad.properties;

import net.minecraft.core.Direction;

public enum ModelQuadFacing {
    POS_X,
    POS_Y,
    POS_Z,
    NEG_X,
    NEG_Y,
    NEG_Z,
    UNASSIGNED;

    public static final ModelQuadFacing[] VALUES = ModelQuadFacing.values();

    /** Total enum values including UNASSIGNED — for storage arrays, not rendering. */
    public static final int COUNT = VALUES.length;

    /** Number of real faces (excludes UNASSIGNED) — use this for render iteration. */
    public static final int FACE_COUNT = COUNT - 1;

    public static final int NONE = 0;
    /** Bitmask of all renderable faces INCLUDING UNASSIGNED (used for slice-mask filtering).
     *  UNASSIGNED stores translucent & non-axis-aligned faces. Render loops use {@link #FACE_COUNT}
     *  to skip iteration over UNASSIGNED where needed (indirect draw, face-culling). */
    public static final int ALL = (1 << COUNT) - 1;

    /** Bitmask of real faces only — for face-culling iteration where UNASSIGNED must be excluded. */
    public static final int REAL_FACES = (1 << FACE_COUNT) - 1;

    public static ModelQuadFacing fromDirection(Direction dir) {
        return switch (dir) {
            case DOWN   -> NEG_Y;
            case UP     -> POS_Y;
            case NORTH  -> NEG_Z;
            case SOUTH  -> POS_Z;
            case WEST   -> NEG_X;
            case EAST   -> POS_X;
        };
    }

    public ModelQuadFacing getOpposite() {
        return switch (this) {
            case POS_Y -> NEG_Y;
            case NEG_Y -> POS_Y;
            case POS_X -> NEG_X;
            case NEG_X -> POS_X;
            case POS_Z -> NEG_Z;
            case NEG_Z -> POS_Z;
            default -> UNASSIGNED;
        };
    }
}
