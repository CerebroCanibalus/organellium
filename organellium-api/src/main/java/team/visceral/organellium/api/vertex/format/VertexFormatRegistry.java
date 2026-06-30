package team.visceral.organellium.api.vertex.format;

import com.mojang.blaze3d.vertex.VertexFormat;
import team.visceral.organellium.api.internal.DependencyInjection;

public interface VertexFormatRegistry {
    VertexFormatRegistry INSTANCE = DependencyInjection.load(VertexFormatRegistry.class,
            "team.visceral.organellium.impl.render.vertex.VertexFormatRegistryImpl");

    static VertexFormatRegistry instance() {
        return INSTANCE;
    }

    VertexFormatDescription get(VertexFormat format);
}