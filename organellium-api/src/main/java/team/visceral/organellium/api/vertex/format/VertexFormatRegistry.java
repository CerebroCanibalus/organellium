// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.vertex.format;

import com.mojang.blaze3d.vertex.VertexFormat;

import java.util.ServiceLoader;

public interface VertexFormatRegistry {
    VertexFormatRegistry INSTANCE = ServiceLoader.load(VertexFormatRegistry.class)
            .findFirst()
            .orElseThrow(() -> new RuntimeException("Could not find VertexFormatRegistry implementation"));

    static VertexFormatRegistry instance() {
        return INSTANCE;
    }

    VertexFormatDescription get(VertexFormat format);
}