// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.vertex.serializer;

import team.visceral.organellium.api.vertex.format.VertexFormatDescription;

import java.util.ServiceLoader;

public interface VertexSerializerRegistry {
    VertexSerializerRegistry INSTANCE = ServiceLoader.load(VertexSerializerRegistry.class)
            .findFirst()
            .orElseThrow(() -> new RuntimeException("Could not find VertexSerializerRegistry implementation"));

    static VertexSerializerRegistry instance() {
        return INSTANCE;
    }

    VertexSerializer get(VertexFormatDescription srcFormat, VertexFormatDescription dstFormat);
}
