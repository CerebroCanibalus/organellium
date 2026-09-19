// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.2b
package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR 0006 paso 1.2b — area de lock por write radius (mecanismo C2ME).
 */
class VanillaStepActionTest {

    // Bootstrap antes de tocar clases de MC (evita envenenar BuiltInRegistries).
    static {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test
    void areaRadius0IsSingleChunk() {
        long[] area = VanillaStepAction.area(new ChunkPos(3, -2), 0);
        assertEquals(1, area.length);
        assertEquals(new ChunkPos(3, -2).toLong(), area[0]);
    }

    @Test
    void areaRadius1Is3x3() {
        long[] area = VanillaStepAction.area(new ChunkPos(0, 0), 1);
        assertEquals(9, area.length);
        Set<Long> unique = new HashSet<>();
        for (long k : area) {
            unique.add(k);
        }
        assertEquals(9, unique.size(), "sin duplicados");
        assertTrue(unique.contains(new ChunkPos(0, 0).toLong()), "incluye el centro");
        assertTrue(unique.contains(new ChunkPos(1, 1).toLong()));
        assertTrue(unique.contains(new ChunkPos(-1, -1).toLong()));
    }

    @Test
    void areaSizeMatchesC2meLockArea() {
        for (int r = 0; r <= 3; r++) {
            assertEquals((2 * r + 1) * (2 * r + 1),
                    VanillaStepAction.area(new ChunkPos(10, 20), r).length,
                    "area de radio " + r);
        }
    }
}
