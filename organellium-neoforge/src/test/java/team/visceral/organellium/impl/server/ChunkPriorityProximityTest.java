// [DELTA] Organellium (2026-09-18) - Module: neoforge - FASE 2.9.C
//
// Test puro de la logica de prioridad por jugador del scheduler-driven driver.
// No necesita mundos ni GL: proximityScore() es aritmetica entera pura.

package team.visceral.organellium.impl.server;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * FASE 2.9.C — verificacion de {@link OrganelliumChunkTaskDriver#proximityScore}.
 *
 * <p>Contrato: menor score = mas urgente. Con jugadores, distancia cuadrada al
 * mas cercano; sin jugadores, distancia cuadrada al origen.</p>
 */
class ChunkPriorityProximityTest {

    @Test
    void noPlayersFallsBackToOriginDistance() {
        int[] none = new int[0];
        assertEquals(0L, OrganelliumChunkTaskDriver.proximityScore(0, 0, none));
        assertEquals(25L, OrganelliumChunkTaskDriver.proximityScore(3, 4, none));
        assertEquals(100L, OrganelliumChunkTaskDriver.proximityScore(-6, 8, none));
    }

    @Test
    void nullPlayersBehavesLikeNoPlayers() {
        assertEquals(25L, OrganelliumChunkTaskDriver.proximityScore(3, 4, null));
    }

    @Test
    void singlePlayerUsesSquaredChunkDistance() {
        int[] one = {10, 0};
        assertEquals(0L, OrganelliumChunkTaskDriver.proximityScore(10, 0, one));
        assertEquals(4L, OrganelliumChunkTaskDriver.proximityScore(12, 0, one));
        assertEquals(25L, OrganelliumChunkTaskDriver.proximityScore(10, 5, one));
    }

    @Test
    void twoPlayersUsesNearest() {
        int[] two = {0, 0, 100, 0};
        // Cerca del segundo jugador (100,0): debe ganar la distancia minima.
        assertEquals(4L, OrganelliumChunkTaskDriver.proximityScore(98, 0, two));
        // Cerca del primero.
        assertEquals(9L, OrganelliumChunkTaskDriver.proximityScore(3, 0, two));
        // Punto medio: 50^2 = 2500 contra ambos.
        assertEquals(2500L, OrganelliumChunkTaskDriver.proximityScore(50, 0, two));
    }

    @Test
    void malformedPlayerArrayFallsBackToOrigin() {
        assertEquals(9L, OrganelliumChunkTaskDriver.proximityScore(3, 0, new int[]{7}));
    }

    @Test
    void sortPutsNearestPlayersFirstAndKeepsTiesStable() {
        List<PendingPhaseFutures.Pending> pending = new ArrayList<>();
        pending.add(new PendingPhaseFutures.Pending(50, 0, "BIOMES", null));   // 2500 de ambos
        pending.add(new PendingPhaseFutures.Pending(98, 0, "NOISE", null));    // 4 del jugador 2
        pending.add(new PendingPhaseFutures.Pending(2, 0, "SURFACE", null));   // 4 del jugador 1
        int[] twoPlayers = {0, 0, 100, 0};

        OrganelliumChunkTaskDriver.sortByProximity(pending, twoPlayers);

        // Los dos de distancia 4 van primero (empate estable: conservan el orden
        // de insercion relativo 98 -> 2); el lejano queda ultimo.
        assertEquals(98, pending.get(0).chunkX());
        assertEquals(2, pending.get(1).chunkX());
        assertEquals(50, pending.get(2).chunkX());
    }

    @Test
    void sortWithoutPlayersOrdersByOriginDistance() {
        List<PendingPhaseFutures.Pending> pending = new ArrayList<>();
        pending.add(new PendingPhaseFutures.Pending(10, 0, "BIOMES", null));
        pending.add(new PendingPhaseFutures.Pending(1, 0, "NOISE", null));
        pending.add(new PendingPhaseFutures.Pending(5, 0, "SURFACE", null));

        OrganelliumChunkTaskDriver.sortByProximity(pending, new int[0]);

        assertEquals(1, pending.get(0).chunkX());
        assertEquals(5, pending.get(1).chunkX());
        assertEquals(10, pending.get(2).chunkX());
    }
}
