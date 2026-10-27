// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.gl.shader.uniform;

import org.lwjgl.opengl.GL30C;

public class GlUniformFloat extends GlUniform<Float> {
    public GlUniformFloat(int index) {
        super(index);
    }

    @Override
    public void set(Float value) {
        this.setFloat(value);
    }

    public void setFloat(float value) {
        if (this.index < 0) {
            return;
        }
        GL30C.glUniform1f(this.index, value);
    }
}
