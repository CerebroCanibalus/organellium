package team.visceral.organellium.engine.workers;

import org.junit.jupiter.api.Test;
import team.visceral.organellium.engine.scheduler.ChunkPosition;
import team.visceral.organellium.engine.scheduler.ChunkScheduler;
import team.visceral.organellium.engine.scheduler.ChunkTask;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link WorldgenWorkerPool} — Engine F8 capa 2.
 * Invariants: the pool drains ready tasks across workers; a task only runs after its
 * dependencies; a failing phase stays pending (not marked done).
 */
class WorldgenWorkerPoolTest {

    private static final String FULL = "FULL";

    @Test
    void poolCompletesFullChainOfChunk() throws Exception {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition pos = new ChunkPosition(0, 0);
        scheduler.registerChunk(pos, 0);

        List<String> executed = new CopyOnWriteArrayList<>();
        WorldgenWorkerPool pool = new WorldgenWorkerPool(scheduler,
                task -> executed.add(task.phase()), 2);
        pool.start();

        // Busy-wait up to 2s for the full chain.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!scheduler.isChunkComplete(pos) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        pool.stop();

        assertTrue(scheduler.isChunkComplete(pos), "chunk should reach FULL");
        assertEquals(List.of(
                "EMPTY", "STRUCTURE_STARTS", "STRUCTURE_REFERENCES", "BIOMES",
                "NOISE", "SURFACE", "CARVERS", "FEATURES",
                "INITIALIZE_LIGHT", "LIGHT", "SPAWN", "FULL"), executed);
    }

    @Test
    void neighbourDependencyIsRespectedByWorkers() throws Exception {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition a = new ChunkPosition(0, 0);
        ChunkPosition b = new ChunkPosition(1, 0);
        scheduler.registerChunk(a, 0);
        scheduler.registerChunk(b, 0);
        // b.FEATURES requires a.NOISE — workers must not run b.FEATURES early.
        scheduler.requireNeighbourPhase(b, "FEATURES", a, "NOISE");

        List<String> executed = new CopyOnWriteArrayList<>();
        WorldgenWorkerPool pool = new WorldgenWorkerPool(scheduler,
                task -> {
                    // Record and simulate work with a tiny delay to force interleaving.
                    executed.add(task.position() + ":" + task.phase());
                    Thread.sleep(2);
                }, 3);
        pool.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while ((!scheduler.isChunkComplete(a) || !scheduler.isChunkComplete(b))
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        pool.stop();

        assertTrue(scheduler.isChunkComplete(a));
        assertTrue(scheduler.isChunkComplete(b));

        // Invariant: b:FEATURES must appear AFTER a:NOISE in execution order.
        int bFeatures = executed.indexOf("ChunkPosition[x=1, z=0]:FEATURES");
        int aNoise = executed.indexOf("ChunkPosition[x=0, z=0]:NOISE");
        assertTrue(aNoise >= 0 && bFeatures >= 0, "both phases should run: " + executed);
        assertTrue(aNoise < bFeatures,
                "b:FEATURES must run after a:NOISE (aNoise=" + aNoise + " bFeatures=" + bFeatures + ") " + executed);
    }

    @Test
    void failingPhaseStaysPending() throws Exception {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition pos = new ChunkPosition(0, 0);
        scheduler.registerChunk(pos, 0);

        WorldgenWorkerPool pool = new WorldgenWorkerPool(scheduler, task -> {
            if (task.phase().equals("BIOMES")) {
                throw new IllegalStateException("boom");
            }
        }, 2);
        pool.start();

        // Give workers time to attempt BIOMES (and fail).
        Thread.sleep(150);
        pool.stop();

        // BIOMES must NOT be marked done; earlier phases completed.
        assertFalse(scheduler.isPhaseDone(pos, "BIOMES"),
                "failed phase must stay pending");
        assertTrue(scheduler.isPhaseDone(pos, "NOISE") || scheduler.isPhaseDone(pos, "EMPTY"),
                "earlier phases may complete");
    }

    @Test
    void twoWorkersCompleteTwoChunks() throws Exception {
        ChunkScheduler scheduler = new ChunkScheduler();
        ChunkPosition a = new ChunkPosition(0, 0);
        ChunkPosition b = new ChunkPosition(0, 2);
        scheduler.registerChunk(a, 0);
        scheduler.registerChunk(b, 0);

        WorldgenWorkerPool pool = new WorldgenWorkerPool(scheduler, task -> {
            Thread.sleep(1);
        }, 2);
        pool.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while ((!scheduler.isChunkComplete(a) || !scheduler.isChunkComplete(b))
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        pool.stop();

        assertTrue(scheduler.isChunkComplete(a));
        assertTrue(scheduler.isChunkComplete(b));
        assertEquals(24, scheduler.taskCount()); // 2 chunks x 12 phases, all present
    }
}
