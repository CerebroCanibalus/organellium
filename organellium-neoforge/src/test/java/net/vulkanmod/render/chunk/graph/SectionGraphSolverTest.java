// [DELTA] CULLING 2.0 (2026-12-20) - F1/F2: puerta del BFS puro y del worker.
package net.vulkanmod.render.chunk.graph;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SectionGraphSolverTest {

    /** Rejilla en cadena 0 -> 1 -> 2 en +X (16 bloques). (o_-) */
    private static SectionGraphSolver.Snapshot cadena(boolean unknownOpen, byte flagMedio, int gen) {
        int n = 3;
        int[] x = {0, 16, 32};
        int[] y = {0, 0, 0};
        int[] z = {0, 0, 0};
        int[] adj = new int[n * 6];
        java.util.Arrays.fill(adj, -1);
        adj[0 * 6 + 5] = 1; // EAST
        adj[1 * 6 + 4] = 0; // WEST
        adj[1 * 6 + 5] = 2;
        adj[2 * 6 + 4] = 1;
        long[] vis = {0L, (flagMedio & SectionGraphSolver.FLAG_COMPILED) != 0 ? -1L : 0L, 0L};
        byte[] flags = {SectionGraphSolver.FLAG_COMPILED | SectionGraphSolver.FLAG_EMPTY, flagMedio,
                SectionGraphSolver.FLAG_COMPILED | SectionGraphSolver.FLAG_EMPTY};
        return new SectionGraphSolver.Snapshot(n, 0, x, y, z, adj, vis, flags,
                true, 0, unknownOpen, false, 0, 0, 0, 0,
                false, new float[24], 0, 0, 0, gen);
    }

    @ParameterizedTest
    @CsvSource({
            "true, 0, true",
            "false, 0, false",
            "true, 1, true"
    })
    void seccionSinDatoOpen(boolean unknownOpen, int flagMedio, boolean debePasar) {
        SectionGraphSolver.Result r = SectionGraphSolver.solve(cadena(unknownOpen, (byte) flagMedio, 1));
        assertTrue(r.visited[0]);
        assertTrue(r.visited[1], "el nodo del medio siempre se visita");
        assertEquals(debePasar, r.visited[2], "detras de seccion sin dato");
        if (unknownOpen && flagMedio == 0) {
            assertTrue(r.desconocidas > 0);
        }
    }

    @Test
    void beYDirtySoloDeVisitadosYNoMutaSnapshot() {
        int n = 3;
        int[] x = {0, 16, 32};
        int[] y = {0, 0, 0};
        int[] z = {0, 0, 0};
        int[] adj = new int[n * 6];
        java.util.Arrays.fill(adj, -1);
        adj[5] = 1;
        adj[1 * 6 + 4] = 0;
        adj[1 * 6 + 5] = 2;
        adj[2 * 6 + 4] = 1;
        long[] vis = {0L, -1L, 0L};
        byte[] flags = {SectionGraphSolver.FLAG_COMPILED | SectionGraphSolver.FLAG_EMPTY | SectionGraphSolver.FLAG_DIRTY,
                SectionGraphSolver.FLAG_COMPILED | SectionGraphSolver.FLAG_HAS_BE,
                SectionGraphSolver.FLAG_COMPILED | SectionGraphSolver.FLAG_EMPTY};
        SectionGraphSolver.Snapshot s = new SectionGraphSolver.Snapshot(n, 0, x, y, z, adj, vis, flags,
                true, 0, true, false, 0, 0, 0, 0, false, new float[24], 0, 0, 0, 7);
        byte[] flagsCopy = flags.clone();
        SectionGraphSolver.Result r = SectionGraphSolver.solve(s);
        assertArrayEqualsInt(new int[]{0}, r.dirty);
        assertArrayEqualsInt(new int[]{1}, r.blockEntities);
        assertArrayEqualsInt(new int[]{1}, r.visible);
        assertEquals(7, r.generation);
        assertTrue(java.util.Arrays.equals(flagsCopy, s.flags), "el snapshot es inmutable");
    }

    @Test
    void workerEntregaGeneracionNuevaYDescartaVieja() throws Exception {
        SectionGraphWorker worker = new SectionGraphWorker("test-cull-graph");
        try {
            worker.submit(cadena(false, (byte) 0, 1));
            SectionGraphSolver.Result r1 = esperar(worker, 1);
            assertNotNull(r1);
            assertEquals(1, r1.generation);
            assertFalse(r1.visited[2]);

            worker.submit(cadena(true, (byte) 0, 2));
            SectionGraphSolver.Result r2 = esperar(worker, 2);
            assertNotNull(r2);
            assertEquals(2, r2.generation);
            assertTrue(r2.visited[2]);

            worker.submit(cadena(false, (byte) 0, 1));
            Thread.yield();
            assertEquals(null, worker.poll(), "una generacion vieja se descarta");
        } finally {
            worker.stop();
        }
    }

    private static SectionGraphSolver.Result esperar(SectionGraphWorker worker, int gen) throws Exception {
        long fin = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < fin) {
            SectionGraphSolver.Result r = worker.poll();
            if (r != null && r.generation == gen) {
                return r;
            }
            Thread.yield();
        }
        return null;
    }

    private static void assertArrayEqualsInt(int[] esperado, int[] real) {
        assertEquals(java.util.Arrays.toString(esperado), java.util.Arrays.toString(real));
    }
}
