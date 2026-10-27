// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/gl/tessellation/GlIndexType.java
// Organellium module: neoforge
package team.visceral.organellium.render.gl.tessellation;

import org.lwjgl.opengl.GL32C;

public enum GlIndexType {
    UNSIGNED_BYTE(GL32C.GL_UNSIGNED_BYTE, 1),
    UNSIGNED_SHORT(GL32C.GL_UNSIGNED_SHORT, 2),
    UNSIGNED_INT(GL32C.GL_UNSIGNED_INT, 4);

    private final int id;
    private final int stride;

    GlIndexType(int id, int stride) {
        this.id = id;
        this.stride = stride;
    }

    public int getFormatId() {
        return this.id;
    }

    public int getStride() {
        return this.stride;
    }
}
