// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.shader;

public enum ChunkShaderTextureSlot {
    BLOCK,
    LIGHT;

    public static final ChunkShaderTextureSlot[] VALUES = ChunkShaderTextureSlot.values();

    public int getTextureUnit() {
        return switch (this) {
            case BLOCK -> 0;
            case LIGHT -> 2;
        };
    }
}
