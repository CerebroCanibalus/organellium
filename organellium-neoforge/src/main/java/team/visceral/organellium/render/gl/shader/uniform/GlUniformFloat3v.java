// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.gl.shader.uniform;

import org.lwjgl.opengl.GL30C;

public class GlUniformFloat3v extends GlUniform<float[]> {
    public GlUniformFloat3v(int index) {
        super(index);
    }

    @Override
    public void set(float[] value) {
        if (this.index < 0) {
            return;
        }
        if (value.length != 3) {
            throw new IllegalArgumentException("value.length != 3");
        }

        GL30C.glUniform3fv(this.index, value);
    }

    public void set(float x, float y, float z) {
        if (this.index < 0) {
            return;
        }
        GL30C.glUniform3f(this.index, x, y, z);
    }
}
