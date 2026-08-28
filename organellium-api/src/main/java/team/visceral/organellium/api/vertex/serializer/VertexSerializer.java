// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/api/vertex/serializer/VertexSerializer.java
// Organellium module: api
package team.visceral.organellium.api.vertex.serializer;

public interface VertexSerializer {
    void serialize(long srcBuffer, long dstBuffer, int count);
}
