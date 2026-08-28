// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.gl.tessellation;

import team.visceral.organellium.impl.gl.device.CommandList;

public interface GlTessellation {
    void delete(CommandList commandList);

    void bind(CommandList commandList);

    void unbind(CommandList commandList);

    GlPrimitiveType getPrimitiveType();
}
