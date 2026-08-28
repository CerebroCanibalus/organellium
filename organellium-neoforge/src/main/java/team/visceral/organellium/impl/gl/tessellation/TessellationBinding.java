// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.gl.tessellation;

import team.visceral.organellium.impl.gl.attribute.GlVertexAttributeBinding;
import team.visceral.organellium.impl.gl.buffer.GlBuffer;
import team.visceral.organellium.impl.gl.buffer.GlBufferTarget;

import java.util.Objects;

public record TessellationBinding(GlBufferTarget target,
                                  GlBuffer buffer,
                                  GlVertexAttributeBinding[] attributeBindings) {
    public static TessellationBinding forVertexBuffer(GlBuffer buffer, GlVertexAttributeBinding[] attributes) {
        Objects.requireNonNull(attributes);
        return new TessellationBinding(GlBufferTarget.ARRAY_BUFFER, buffer, attributes);
    }

    public static TessellationBinding forElementBuffer(GlBuffer buffer) {
        return new TessellationBinding(GlBufferTarget.ELEMENT_BUFFER, buffer, new GlVertexAttributeBinding[0]);
    }
}
