// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.region;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@DisplayName("RegionKey")
class RegionKeyTest {

    @Test
    @DisplayName("chunks 0..7 map to region (0,0)")
    void lowerQuadrant() {
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 8; z++) {
                RegionKey r = RegionKey.fromChunk(x, z);
                assertEquals(0, r.regionX(), "chunk (" + x + "," + z + ") X");
                assertEquals(0, r.regionZ(), "chunk (" + x + "," + z + ") Z");
            }
        }
    }

    @Test
    @DisplayName("chunk (8,8) maps to region (1,1)")
    void upperEdge() {
        RegionKey r = RegionKey.fromChunk(8, 8);
        assertEquals(1, r.regionX());
        assertEquals(1, r.regionZ());
    }

    @Test
    @DisplayName("chunk (15,15) maps to region (1,1)")
    void lastChunkInRegion() {
        RegionKey r = RegionKey.fromChunk(15, 15);
        assertEquals(1, r.regionX());
        assertEquals(1, r.regionZ());
    }

    @Test
    @DisplayName("chunk (16,16) maps to region (2,2)")
    void nextRegionStart() {
        RegionKey r = RegionKey.fromChunk(16, 16);
        assertEquals(2, r.regionX());
        assertEquals(2, r.regionZ());
    }

    @Test
    @DisplayName("negative chunk coords use floor division")
    void negativeCoordinates() {
        // chunk (-1, -1) should map to region (-1, -1), NOT (0, 0).
        RegionKey r = RegionKey.fromChunk(-1, -1);
        assertEquals(-1, r.regionX());
        assertEquals(-1, r.regionZ());

        // chunk (-8, -8) is the lower-left corner of region (-1, -1).
        RegionKey r2 = RegionKey.fromChunk(-8, -8);
        assertEquals(-1, r2.regionX());
        assertEquals(-1, r2.regionZ());

        // chunk (-9, -9) maps to region (-2, -2).
        RegionKey r3 = RegionKey.fromChunk(-9, -9);
        assertEquals(-2, r3.regionX());
        assertEquals(-2, r3.regionZ());
    }

    @Test
    @DisplayName("equals + hashCode for same coords")
    void equalsHashCode() {
        RegionKey a = new RegionKey(3, 5);
        RegionKey b = new RegionKey(3, 5);
        RegionKey c = new RegionKey(3, 6);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
        assertNotEquals(a, null);
        assertNotEquals(a, "string");
    }

    @Test
    @DisplayName("minChunkX / maxChunkX return region boundaries")
    void boundaries() {
        RegionKey r = new RegionKey(2, -1);
        assertEquals(16, r.minChunkX());   // 2 * 8
        assertEquals(24, r.maxChunkX());   // 16 + 8
        assertEquals(-8, r.minChunkZ());   // -1 * 8
        assertEquals(0, r.maxChunkZ());    // -8 + 8
    }

    @Test
    @DisplayName("toString is debug-friendly")
    void toStringTest() {
        RegionKey r = new RegionKey(1, 2);
        assertEquals("RegionKey{1,2}", r.toString());
    }
}