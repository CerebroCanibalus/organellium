package team.visceral.organellium.impl.cauce.snapshot;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jetbrains.annotations.Nullable;
import team.visceral.organellium.api.MeshAppender;
import team.visceral.organellium.api.ChunkMeshEvent;
import team.visceral.organellium.impl.world.cloned.ChunkRenderContext;
import team.visceral.organellium.impl.world.cloned.ClonedChunkSection;

import java.util.List;

public final class CauceChunkRenderContext {
    private static final int NEIGHBOR_BLOCK_RADIUS = 2;
    private static final int NEIGHBOR_CHUNK_RADIUS = 1;
    private static final int SECTION_ARRAY_LENGTH = 1 + (NEIGHBOR_CHUNK_RADIUS * 2);
    private static final int SECTION_ARRAY_SIZE = SECTION_ARRAY_LENGTH * SECTION_ARRAY_LENGTH * SECTION_ARRAY_LENGTH;

    private CauceChunkRenderContext() {
    }

    public static @Nullable ChunkRenderContext prepare(ClientLevel world, SectionPos origin, SectionSnapshotCache snapshotCache) {
        ChunkSnapshot originSnapshot = snapshotCache.acquire(origin.getX(), origin.getZ());

        if (originSnapshot == null) {
            return null;
        }

        int originSectionIndex = world.getSectionIndexFromSectionY(origin.getY());
        SectionSnapshot originSection = originSnapshot.getSection(originSectionIndex);

        List<MeshAppender> meshAppenders = ChunkMeshEvent.post(world, origin);
        boolean isEmpty = (originSection == null || originSection.hasOnlyAir()) && meshAppenders.isEmpty();

        if (isEmpty) {
            return null;
        }

        BoundingBox volume = new BoundingBox(origin.minBlockX() - NEIGHBOR_BLOCK_RADIUS,
                origin.minBlockY() - NEIGHBOR_BLOCK_RADIUS,
                origin.minBlockZ() - NEIGHBOR_BLOCK_RADIUS,
                origin.maxBlockX() + NEIGHBOR_BLOCK_RADIUS,
                origin.maxBlockY() + NEIGHBOR_BLOCK_RADIUS,
                origin.maxBlockZ() + NEIGHBOR_BLOCK_RADIUS);

        final int minChunkX = origin.getX() - NEIGHBOR_CHUNK_RADIUS;
        final int minChunkY = origin.getY() - NEIGHBOR_CHUNK_RADIUS;
        final int minChunkZ = origin.getZ() - NEIGHBOR_CHUNK_RADIUS;

        final int maxChunkX = origin.getX() + NEIGHBOR_CHUNK_RADIUS;
        final int maxChunkY = origin.getY() + NEIGHBOR_CHUNK_RADIUS;
        final int maxChunkZ = origin.getZ() + NEIGHBOR_CHUNK_RADIUS;

        ClonedChunkSection[] sections = new ClonedChunkSection[SECTION_ARRAY_SIZE];

        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                ChunkSnapshot chunkSnapshot = snapshotCache.acquire(chunkX, chunkZ);

                if (chunkSnapshot == null) {
                    return null;
                }

                for (int chunkY = minChunkY; chunkY <= maxChunkY; chunkY++) {
                    int sectionIndex = world.getSectionIndexFromSectionY(chunkY);
                    SectionSnapshot sectionSnapshot = chunkSnapshot.getSection(sectionIndex);
                    SectionPos pos = SectionPos.of(chunkX, chunkY, chunkZ);

                    sections[getLocalSectionIndex(chunkX - minChunkX, chunkY - minChunkY, chunkZ - minChunkZ)] =
                            new ClonedChunkSection(world, pos, sectionSnapshot);
                }
            }
        }

        return new ChunkRenderContext(origin, sections, volume).withMeshAppenders(meshAppenders);
    }

    private static int getLocalSectionIndex(int x, int y, int z) {
        return (y * SECTION_ARRAY_LENGTH * SECTION_ARRAY_LENGTH) + (z * SECTION_ARRAY_LENGTH) + x;
    }
}
