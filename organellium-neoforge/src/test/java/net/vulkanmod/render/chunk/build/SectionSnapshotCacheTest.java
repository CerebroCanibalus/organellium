// [DELTA] (2026-10-28) - Module: neoforge
package net.vulkanmod.render.chunk.build;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.DataLayer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrato de {@link SectionSnapshotCache} (Cauce-V C1). Solo logica de cache: no toca Vulkan,
 * ni paletas, ni el motor de luz (los {@code states} van a null), asi que corre en cualquier JVM.
 */
class SectionSnapshotCacheTest {

    private static DataLayer[] light() {
        DataLayer[] layers = new DataLayer[2];
        layers[0] = new DataLayer(0);
        layers[1] = new DataLayer(15);
        return layers;
    }

    @Test
    void peekDevuelveLoAlmacenadoYCuentaAciertos() {
        SectionSnapshotCache cache = new SectionSnapshotCache();
        SectionPos pos = SectionPos.of(3, 4, 5);
        DataLayer[] light = light();

        assertNull(cache.peek(pos), "cache vacia no puede acertar");

        SectionSnapshotCache.Snapshot stored = cache.store(pos, null, light);

        assertNotNull(stored);
        assertSame(stored, cache.peek(pos), "el acierto devuelve la misma copia, sin recopiarla");
        assertSame(light, stored.light());
        assertNull(stored.states(), "solo-aire se guarda como states == null");
    }

    @Test
    void invalidarUnaColumnaNoTocaLasDemas() {
        SectionSnapshotCache cache = new SectionSnapshotCache();

        SectionPos a = SectionPos.of(1, 0, 1);
        SectionPos b = SectionPos.of(2, 0, 1);
        SectionPos c = SectionPos.of(1, 5, 1);

        cache.store(a, null, light());
        cache.store(b, null, light());
        cache.store(c, null, light());

        cache.invalidateColumn(1, 1);

        assertNull(cache.peek(a), "la columna invalidada pierde la seccion de abajo");
        assertNull(cache.peek(c), "la columna invalidada pierde la seccion de arriba");
        assertNotNull(cache.peek(b), "la columna vecina sobrevive");
        assertEquals(1, cache.size());
    }

    @Test
    void clearVaciaLaCache() {
        SectionSnapshotCache cache = new SectionSnapshotCache();

        cache.store(SectionPos.of(0, 0, 0), null, light());
        assertTrue(cache.size() > 0);

        cache.clear();

        assertEquals(0, cache.size());
        assertNull(cache.peek(SectionPos.of(0, 0, 0)));
    }

    @Test
    void elTechoDeEntradasSeRespeta() {
        SectionSnapshotCache cache = new SectionSnapshotCache();
        int before = cache.size();

        for (int y = 0; y < 2000; y++) {
            cache.store(SectionPos.of(y & 7, y, y & 15), null, light());
        }

        // Eviccion por techo: nunca se queda con miles de copias vivas. (o_o)
        assertTrue(cache.size() <= 512, "la cache crecio sin techo: " + cache.size());
        assertTrue(cache.size() < 2000, "no se evacuo nada");
        assertTrue(before == 0);
    }

    @Test
    void dosAciertosNoDevuelvenCopiasDistintas() {
        SectionSnapshotCache cache = new SectionSnapshotCache();
        SectionPos pos = SectionPos.of(-7, 12, 9);

        SectionSnapshotCache.Snapshot first = cache.store(pos, null, light());
        SectionSnapshotCache.Snapshot second = cache.peek(pos);

        assertNotSame(null, second);
        assertSame(first, second);
    }
}