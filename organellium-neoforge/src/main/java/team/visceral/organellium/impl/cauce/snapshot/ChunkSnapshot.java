package team.visceral.organellium.impl.cauce.snapshot;

import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.NotNull;

// [DELTA] — Módulo Cauce: snapshot inmutable de los datos de un chunk para build async.
// Copia los estados de bloques/luz/neighbours necesarios para que la compilación
// sea independiente del mundo en vivo (sin data races con el hilo de render).
public final class ChunkSnapshot {
    private final ChunkPos pos;
    private final SectionSnapshot[] sections;
    private final long timestamp;

    public ChunkSnapshot(@NotNull ChunkPos pos, @NotNull SectionSnapshot[] sections, long timestamp) {
        this.pos = pos;
        this.sections = sections;
        this.timestamp = timestamp;
    }

    public @NotNull ChunkPos getPos() {
        return this.pos;
    }

    public @NotNull SectionSnapshot[] getSections() {
        return this.sections;
    }

    public SectionSnapshot getSection(int sectionIndex) {
        return this.sections[sectionIndex];
    }

    public long getTimestamp() {
        return this.timestamp;
    }
}
