// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.gl.array;

import team.visceral.organellium.render.gl.GlObject;
import org.lwjgl.opengl.GL30C;

/**
 * Provides Vertex Array functionality on supported platforms.
 */
public class GlVertexArray extends GlObject {
    public static final int NULL_ARRAY_ID = 0;

    public GlVertexArray() {
        this.setHandle(GL30C.glGenVertexArrays());
    }
}
