// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.region;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("RegionPartitioner")
class RegionPartitionerTest {

    /** Minimal chunk key — just x/z. */
    private static final class CK implements RegionPartitioner.ChunkKey {
        final int cx, cz;
        CK(int cx, int cz) { this.cx = cx; this.cz = cz; }
        @Override public int chunkX() { return cx; }
        @Override public int chunkZ() { return cz; }
        @Override public String toString() { return "(" + cx + "," + cz + ")"; }
    }

    @Test
    @DisplayName("groups 64 chunks into one region")
    void singleRegion() {
        List<CK> chunks = new ArrayList<>();
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 8; z++) {
                chunks.add(new CK(x, z));
            }
        }
        Map<RegionKey, List<CK>> result = RegionPartitioner.partitionByRegion(chunks);
        assertEquals(1, result.size(), "8x8 chunks should be one region");
        RegionKey onlyKey = result.keySet().iterator().next();
        assertEquals(0, onlyKey.regionX());
        assertEquals(0, onlyKey.regionZ());
        assertEquals(64, result.get(onlyKey).size());
    }

    @Test
    @DisplayName("chunks straddling two regions split correctly")
    void splitAcrossTwoRegions() {
        List<CK> chunks = List.of(
                new CK(0, 0),   // region (0,0)
                new CK(7, 7),   // region (0,0)
                new CK(8, 8),   // region (1,1)
                new CK(15, 15)  // region (1,1)
        );
        Map<RegionKey, List<CK>> result = RegionPartitioner.partitionByRegion(chunks);
        assertEquals(2, result.size(), "should split into 2 regions");
        assertEquals(2, result.get(new RegionKey(0, 0)).size());
        assertEquals(2, result.get(new RegionKey(1, 1)).size());
    }

    @Test
    @DisplayName("countByRegion returns chunk counts per region")
    void countPerRegion() {
        List<CK> chunks = List.of(
                new CK(0, 0), new CK(1, 1), new CK(7, 7),    // region (0,0): 3 chunks
                new CK(8, 8), new CK(9, 9)                   // region (1,1): 2 chunks
        );
        Map<RegionKey, Integer> counts = RegionPartitioner.countByRegion(chunks);
        assertEquals(2, counts.size());
        assertEquals(3, counts.get(new RegionKey(0, 0)));
        assertEquals(2, counts.get(new RegionKey(1, 1)));
    }

    @Test
    @DisplayName("partitionByRegionOrdered returns TreeMap with ascending region keys")
    void orderedPartition() {
        List<CK> chunks = new ArrayList<>();
        chunks.add(new CK(16, 16));  // region (2, 2)
        chunks.add(new CK(0, 0));    // region (0, 0)
        chunks.add(new CK(8, 0));    // region (1, 0)
        Map<RegionKey, List<CK>> result = RegionPartitioner.partitionByRegionOrdered(chunks);
        assertTrue(result instanceof TreeMap, "ordered variant must return TreeMap");
        // Iteration order must be (0,0), (1,0), (2,2).
        var it = result.keySet().iterator();
        assertEquals(new RegionKey(0, 0), it.next());
        assertEquals(new RegionKey(1, 0), it.next());
        assertEquals(new RegionKey(2, 2), it.next());
    }

    @Test
    @DisplayName("negative chunk coords partition correctly")
    void negativeCoords() {
        List<CK> chunks = List.of(
                new CK(-1, -1),   // region (-1, -1)
                new CK(-9, -9),   // region (-2, -2)
                new CK(0, 0)      // region (0, 0)
        );
        Map<RegionKey, List<CK>> result = RegionPartitioner.partitionByRegion(chunks);
        assertEquals(3, result.size());
        assertNotNull(result.get(new RegionKey(-1, -1)));
        assertNotNull(result.get(new RegionKey(-2, -2)));
        assertNotNull(result.get(new RegionKey(0, 0)));
    }

    @Test
    @DisplayName("empty collection returns empty map")
    void emptyCollection() {
        Map<RegionKey, List<CK>> result = RegionPartitioner.partitionByRegion(List.of());
        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("1000 chunks across many regions all grouped correctly")
    void thousandChunks() {
        // 32x32 grid = 1024 chunks = 16 regions (4x4 region grid).
        List<CK> chunks = new ArrayList<>();
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 32; z++) {
                chunks.add(new CK(x, z));
            }
        }
        Map<RegionKey, List<CK>> result = RegionPartitioner.partitionByRegion(chunks);
        assertEquals(16, result.size(), "32x32 chunks should be 4x4 regions");
        for (List<CK> regionChunks : result.values()) {
            assertEquals(64, regionChunks.size(), "each region should have exactly 64 chunks");
        }
    }
}