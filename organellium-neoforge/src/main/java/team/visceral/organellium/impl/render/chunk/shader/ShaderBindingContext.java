// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.shader;

import team.visceral.organellium.impl.gl.shader.uniform.GlUniform;
import team.visceral.organellium.impl.gl.shader.uniform.GlUniformBlock;

import java.util.function.IntFunction;

public interface ShaderBindingContext {
    <U extends GlUniform<?>> U bindUniform(String name, IntFunction<U> factory);

    GlUniformBlock bindUniformBlock(String name, int bindingPoint);

    default int getProgramHandle() {
        throw new UnsupportedOperationException("This binding context does not expose a program handle");
    }
}
