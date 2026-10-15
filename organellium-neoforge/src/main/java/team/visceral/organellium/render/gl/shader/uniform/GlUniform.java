// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.gl.shader.uniform;

public abstract class GlUniform<T> {
    protected final int index;

    protected GlUniform(int index) {
        this.index = index;
    }

    public int getLocation() {
        return this.index;
    }

    public abstract void set(T value);
}
