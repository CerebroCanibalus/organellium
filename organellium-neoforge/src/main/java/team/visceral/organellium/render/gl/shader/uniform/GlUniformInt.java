// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.gl.shader.uniform;

import org.lwjgl.opengl.GL30C;

public class GlUniformInt extends GlUniform<Integer> {
    public GlUniformInt(int index) {
        super(index);
    }

    @Override
    public void set(Integer value) {
        this.setInt(value);
    }

    public void setInt(int value) {
        if (this.index < 0) {
            return;
        }
        GL30C.glUniform1i(this.index, value);
    }
}
