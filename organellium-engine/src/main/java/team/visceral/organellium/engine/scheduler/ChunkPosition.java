package team.visceral.organellium.engine.scheduler;

/**
 * Immutable chunk column position (block coordinates / 16).
 *
 * <p>Pure logic, no Minecraft dependency — the Engine uses this instead of MC's
 * {@code ChunkPos} so it stays testable without a server (pattern validated with
 * Cytoplasm and SectionRenderDataUnsafe).</p>
 */
// [DELTA] — Organellium Engine (F8): scheduler puro.
public record ChunkPosition(int x, int z) {
    /** Manhattan distance in chunks to another position. */
    public int manhattanDistanceTo(ChunkPosition other) {
        return Math.abs(x - other.x()) + Math.abs(z - other.z());
    }

    /** The 4 cardinal neighbours (N/S/E/W). */
    public ChunkPosition[] neighbours4() {
        return new ChunkPosition[] {
                new ChunkPosition(x - 1, z), // west
                new ChunkPosition(x + 1, z), // east
                new ChunkPosition(x, z - 1), // north
                new ChunkPosition(x, z + 1)  // south
        };
    }
}
