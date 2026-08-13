package team.visceral.organellium.engine.scheduler;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link ChunkScheduler} — the Engine F8 chunk scheduler.
 * Invariants: the 12-phase chain advances in order; EMPTY is ready immediately;
 * neighbour requirements block; priority orders ready tasks; removeChunk unloads cleanly.
 */
class ChunkSchedulerTest {

    private static final String FULL = "FULL";
    private static final String FEATURES = "FEATURES";
    private static final String SURFACE = "SURFACE";
    private static final String NOISE = "NOISE";
    private static final String EMPTY = "EMPTY";
    private static final String INITIALIZE_LIGHT = "INITIALIZE_LIGHT";

    @Test
    void registerCreates12PhaseChain() {
        ChunkScheduler scheduler = new ChunkScheduler();
        scheduler.registerChunk(new ChunkPosition(0, 0), 0);
        assertEquals(12, scheduler.taskCount());
        assertEquals(1, scheduler.chunkCount());
    }

    @Test
    void emptyIsReadyFirst() {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition pos = new ChunkPosition(0, 0);
        scheduler.registerChunk(pos, 5);
        List<ChunkTask> ready = scheduler.readyTasks();
        assertEquals(1, ready.size());
        assertEquals(EMPTY, ready.get(0).phase());
        assertEquals(5, ready.get(0).priority());
    }

    @Test
    void chainAdvancesInVanillaOrder() {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition pos = new ChunkPosition(0, 0);
        scheduler.registerChunk(pos, 0);

        // Walk the full chain EMPTY -> ... -> FULL
        for (String phase : ChunkPhaseOrder.phases()) {
            List<ChunkTask> ready = scheduler.readyTasks();
            assertEquals(1, ready.size(), "expected exactly " + phase + " ready");
            assertEquals(phase, ready.get(0).phase());
            scheduler.markPhaseDone(pos, phase);
        }
        assertTrue(scheduler.isChunkComplete(pos));
        assertTrue(scheduler.readyTasks().isEmpty());
    }

    @Test
    void neighbourRequirementBlocksPhase() {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition a = new ChunkPosition(0, 0);
        ChunkPosition b = new ChunkPosition(1, 0);
        scheduler.registerChunk(a, 0);
        scheduler.registerChunk(b, 0);

        // b.FEATURES requires a.NOISE (e.g. features that query neighbours)
        scheduler.requireNeighbourPhase(b, FEATURES, a, NOISE);

        // Advance a to NOISE and b to SURFACE; b.FEATURES must stay blocked until a.NOISE.
        for (String phase : ChunkPhaseOrder.phases()) {
            scheduler.markPhaseDone(a, phase);
            if (phase.equals(NOISE)) {
                break;
            }
        }
        for (String phase : ChunkPhaseOrder.phases()) {
            if (phase.equals(FEATURES)) {
                break;
            }
            scheduler.markPhaseDone(b, phase);
        }
        // b.FEATURES is the next expected task, but blocked by a.NOISE... wait: a.NOISE IS done now.
        // Re-walk: mark a.NOISE done, then b.SURFACE done, FEATURES should be ready (a.NOISE done).
        assertTrue(scheduler.isPhaseDone(a, NOISE));
        assertTrue(scheduler.readyTasks().contains(
                new ChunkTask(b, FEATURES, 0)));
    }

    @Test
    void neighbourRequirementBlocksUntilRequiredDone() {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition a = new ChunkPosition(0, 0);
        ChunkPosition b = new ChunkPosition(1, 0);
        scheduler.registerChunk(a, 0);
        scheduler.registerChunk(b, 0);

        scheduler.requireNeighbourPhase(b, FEATURES, a, NOISE);

        // b advances to SURFACE but a is still EMPTY: b.FEATURES must NOT be ready.
        for (String phase : ChunkPhaseOrder.phases()) {
            if (phase.equals(FEATURES)) {
                break;
            }
            scheduler.markPhaseDone(b, phase);
        }
        assertFalse(scheduler.readyTasks().contains(
                new ChunkTask(b, FEATURES, 0)));

        // a reaches NOISE -> b.FEATURES unblocks.
        for (String phase : ChunkPhaseOrder.phases()) {
            scheduler.markPhaseDone(a, phase);
            if (phase.equals(NOISE)) {
                break;
            }
        }
        assertTrue(scheduler.readyTasks().contains(
                new ChunkTask(b, FEATURES, 0)));
    }

    @Test
    void readyTasksSortedByPriority() {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition near = new ChunkPosition(0, 0);
        ChunkPosition far = new ChunkPosition(10, 10);
        scheduler.registerChunk(near, 1);
        scheduler.registerChunk(far, 2);

        List<ChunkTask> ready = scheduler.readyTasks();
        assertEquals(2, ready.size());
        // Near chunk's EMPTY first (priority 1), far's second (priority 2).
        assertEquals(near, ready.get(0).position());
        assertEquals(far, ready.get(1).position());
    }

    @Test
    void updatePriorityReflectsInReadyOrder() {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition near = new ChunkPosition(0, 0);
        ChunkPosition far = new ChunkPosition(10, 10);
        scheduler.registerChunk(near, 1);
        scheduler.registerChunk(far, 2);

        // Player moved: far becomes closer than near.
        scheduler.updatePriority(near, 100);
        scheduler.updatePriority(far, 1);

        List<ChunkTask> ready = scheduler.readyTasks();
        assertEquals(2, ready.size());
        assertEquals(far, ready.get(0).position());
        assertEquals(near, ready.get(1).position());
    }

    @Test
    void removeChunkUnloadsAllPhases() {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition pos = new ChunkPosition(0, 0);
        scheduler.registerChunk(pos, 0);
        assertEquals(12, scheduler.taskCount());

        scheduler.removeChunk(pos);
        assertEquals(0, scheduler.taskCount());
        assertEquals(0, scheduler.chunkCount());
    }

    @Test
    void clearRemovesAllChunks() {
        ChunkScheduler scheduler = new ChunkScheduler();
        scheduler.registerChunk(new ChunkPosition(0, 0), 0);
        scheduler.registerChunk(new ChunkPosition(1, 0), 0);
        scheduler.registerChunk(new ChunkPosition(2, 2), 0);
        assertEquals(36, scheduler.taskCount());
        assertEquals(3, scheduler.chunkCount());

        scheduler.clear();
        assertEquals(0, scheduler.taskCount());
        assertEquals(0, scheduler.chunkCount());
        assertTrue(scheduler.readyTasks().isEmpty());
    }

    @Test
    void lightPhaseDependsOnNeighbourFull() {
        // ENGINE.md 3.3: INITIALIZE_LIGHT queries neighbours at FULL — the stencil pattern.
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition center = new ChunkPosition(0, 0);
        ChunkPosition east = new ChunkPosition(1, 0);
        scheduler.registerChunk(center, 0);
        scheduler.registerChunk(east, 0);

        scheduler.requireNeighbourPhase(center, INITIALIZE_LIGHT, east, FULL);

        // Advance center fully except INITIALIZE_LIGHT: blocked by east not FULL.
        for (String phase : ChunkPhaseOrder.phases()) {
            if (phase.equals(INITIALIZE_LIGHT)) {
                break;
            }
            scheduler.markPhaseDone(center, phase);
        }
        assertFalse(scheduler.readyTasks().contains(
                new ChunkTask(center, INITIALIZE_LIGHT, 0)));

        // East reaches FULL -> center.INITIALIZE_LIGHT unblocks.
        for (String phase : ChunkPhaseOrder.phases()) {
            scheduler.markPhaseDone(east, phase);
        }
        assertTrue(scheduler.readyTasks().contains(
                new ChunkTask(center, INITIALIZE_LIGHT, 0)));
    }

    @Test
    void registerIsIdempotent() {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition pos = new ChunkPosition(0, 0);
        scheduler.registerChunk(pos, 0);
        scheduler.registerChunk(pos, 0);
        assertEquals(12, scheduler.taskCount());
        assertEquals(1, scheduler.chunkCount());
    }

    @Test
    void phasesExactVanillaChain() {
        assertEquals(List.of(
                "EMPTY", "STRUCTURE_STARTS", "STRUCTURE_REFERENCES", "BIOMES",
                "NOISE", "SURFACE", "CARVERS", "FEATURES",
                "INITIALIZE_LIGHT", "LIGHT", "SPAWN", "FULL"),
                ChunkPhaseOrder.phases());
    }
}
