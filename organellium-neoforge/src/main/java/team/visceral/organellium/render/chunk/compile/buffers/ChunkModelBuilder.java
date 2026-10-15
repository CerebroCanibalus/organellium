// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.chunk.compile.buffers;

import team.visceral.organellium.render.model.quad.properties.ModelQuadFacing;
import team.visceral.organellium.render.chunk.terrain.material.Material;
import team.visceral.organellium.render.chunk.vertex.builder.ChunkMeshBufferBuilder;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

public interface ChunkModelBuilder {
    ChunkMeshBufferBuilder getVertexBuffer(ModelQuadFacing facing);

    void addSprite(TextureAtlasSprite sprite);

    ChunkModelVertexConsumer asVertexConsumer(Material material);
}
