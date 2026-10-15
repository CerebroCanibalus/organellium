// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.snapshot;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jetbrains.annotations.Nullable;

// Lee el mundo en vivo en el hilo de render y produce un ChunkSnapshot inmutable
// listo para consumir por un worker de Cauce.
public final class ChunkSnapshotProvider {
    private final ClientLevel level;

    public ChunkSnapshotProvider(ClientLevel level) {
        this.level = level;
    }

    public @Nullable ChunkSnapshot takeSnapshot(int chunkX, int chunkZ) {
        LevelChunk chunk = this.level.getChunk(chunkX, chunkZ);

        if (chunk == null) {
            return null;
        }

        int minSection = this.level.getMinSection();
        int maxSection = this.level.getMaxSection();
        int sectionCount = maxSection - minSection;

        SectionSnapshot[] sections = new SectionSnapshot[sectionCount];

        for (int sectionY = minSection; sectionY < maxSection; sectionY++) {
            int index = this.level.getSectionIndexFromSectionY(sectionY);
            LevelChunkSection section = chunk.getSections()[index];
            SectionPos pos = SectionPos.of(chunkX, sectionY, chunkZ);

            sections[index] = new SectionSnapshot(this.level, chunk, section, pos);
        }

        return new ChunkSnapshot(chunk.getPos(), sections, System.nanoTime());
    }

    public @Nullable ChunkSnapshot takeSnapshot(ChunkPos pos) {
        return this.takeSnapshot(pos.x, pos.z);
    }
}
