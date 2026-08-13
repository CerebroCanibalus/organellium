package team.visceral.cytoplasm.scheduler;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link TaskGraph} — the DAG foundation of the Engine chunk scheduler (F8).
 * Invariants: readyTasks only exposes tasks with all deps done; markDone unblocks
 * dependents; done tasks are never ready again.
 */
class TaskGraphTest {

    @Test
    void isolatedTaskIsReadyImmediately() {
        var graph = new TaskGraph<String>();
        graph.node("a", "payload");
        assertEquals(List.of("a"), graph.readyTasks());
    }

    @Test
    void dependencyBlocksUntilDone() {
        var graph = new TaskGraph<String>();
        graph.dependsOn("child", "parent");
        // child blocked, parent ready
        assertEquals(List.of("parent"), graph.readyTasks());
        graph.markDone("parent");
        assertEquals(List.of("child"), graph.readyTasks());
    }

    @Test
    void chainAdvancesInOrder() {
        var graph = new TaskGraph<String>();
        // worldgen-style chain: EMPTY -> STRUCTURE_STARTS -> BIOMES
        graph.dependsOn("STRUCTURE_STARTS", "EMPTY");
        graph.dependsOn("BIOMES", "STRUCTURE_STARTS");
        assertTrue(graph.readyTasks().contains("EMPTY"));
        assertFalse(graph.readyTasks().contains("STRUCTURE_STARTS"));
        graph.markDone("EMPTY");
        assertTrue(graph.readyTasks().contains("STRUCTURE_STARTS"));
        graph.markDone("STRUCTURE_STARTS");
        assertTrue(graph.readyTasks().contains("BIOMES"));
        graph.markDone("BIOMES");
        assertTrue(graph.readyTasks().isEmpty());
    }

    @Test
    void neighbourDependenciesWorldgenStyle() {
        // A chunk's FEATURES phase depends on its own SURFACE AND its neighbour reaching NOISE.
        var graph = new TaskGraph<String>();
        graph.dependsOn("chunkX.SURFACE", "chunkX.NOISE");
        graph.dependsOn("chunkX.FEATURES", "chunkX.SURFACE");
        graph.dependsOn("chunkX.FEATURES", "neighbour.NOISE");

        graph.markDone("chunkX.NOISE");
        assertTrue(graph.readyTasks().contains("chunkX.SURFACE"));
        graph.markDone("chunkX.SURFACE");
        // FEATURES still blocked: neighbour.NOISE not done
        assertFalse(graph.readyTasks().contains("chunkX.FEATURES"));
        graph.markDone("neighbour.NOISE");
        assertTrue(graph.readyTasks().contains("chunkX.FEATURES"));
    }

    @Test
    void doneTaskIsNeverReadyAgain() {
        var graph = new TaskGraph<String>();
        graph.node("a", null);
        graph.markDone("a");
        assertTrue(graph.readyTasks().isEmpty());
    }

    @Test
    void sizeAndClear() {
        var graph = new TaskGraph<String>();
        graph.dependsOn("a", "b");
        assertEquals(2, graph.size());
        graph.clear();
        assertEquals(0, graph.size());
    }

    @Test
    void removeKeyDeletesNode() {
        var graph = new TaskGraph<String>();
        graph.node("a", null);
        assertTrue(graph.removeKey("a"));
        assertEquals(0, graph.size());
        assertFalse(graph.removeKey("a")); // idempotent
    }

    @Test
    void dependentsStayBlockedAfterDependencyRemoved() {
        // Unloading a neighbour chunk removes its nodes; a dependent that referenced
        // it must NOT become ready (the dep edge remains unsatisfied).
        var graph = new TaskGraph<String>();
        graph.dependsOn("chunkX.FEATURES", "chunkX.SURFACE");
        graph.dependsOn("chunkX.FEATURES", "neighbour.NOISE");
        graph.markDone("chunkX.SURFACE");
        assertFalse(graph.readyTasks().contains("chunkX.FEATURES"));
        graph.removeKey("neighbour.NOISE");
        // still blocked: edge to removed key stays
        assertFalse(graph.readyTasks().contains("chunkX.FEATURES"));
    }

    @Test
    void removeOneChainNodeLeavesSiblings() {
        var graph = new TaskGraph<String>();
        graph.dependsOn("chunk.BIOMES", "chunk.NOISE");
        graph.dependsOn("chunk.SURFACE", "chunk.NOISE");
        graph.markDone("chunk.NOISE");
        assertEquals(2, graph.readyTasks().size());
        graph.removeKey("chunk.BIOMES");
        assertEquals(1, graph.readyTasks().size());
        assertTrue(graph.readyTasks().contains("chunk.SURFACE"));
    }
}
