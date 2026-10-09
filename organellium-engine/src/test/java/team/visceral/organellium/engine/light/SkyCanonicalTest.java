// [DELTA] Organellium (2026-10-09) - Module: engine
package team.visceral.organellium.engine.light;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D0 - {@link SkyCanonical}: la luz de cielo canonica como funcion pura.
 * Gates: (a) bit-determinismo (mismo input -> misma salida; basura inicial ->
 * misma salida), (b) semantica de fuentes identica a ChunkSkyLightSources
 * (primera arista ocluida desde arriba = piso de fuentes; columna abierta =
 * sin fuente), (c) la franja de superficie (el patron del wobble B0: decaimiento
 * lateral bajo un techo) como valores esperados fijos, (d) oclusion por caras
 * respetada con lightBlock = 0, (e) piso de fuentes explicito (D1) = escaneo
 * interno.
 */
class SkyCanonicalTest {

    private static void box(Long2IntOpenHashMap map,
            int x0, int y0, int z0, int x1, int y1, int z1, int lightBlock) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    map.put(SimpleLightLevels.key(x, y, z), lightBlock);
                }
            }
        }
    }

    private static Long2IntOpenHashMap copy(Long2IntOpenHashMap map) {
        return new Long2IntOpenHashMap(map);
    }

    @Test
    void sourceFloorIsFirstOccludedEdgeFromAbove() {
        Long2IntOpenHashMap map = new Long2IntOpenHashMap();
        box(map, 0, 0, 0, 3, 0, 3, 15); // piso opaco en y=0
        SimpleLightLevels levels = new SimpleLightLevels(map);

        assertEquals(1, SkyCanonical.lowestSourceY(levels, SkyCanonical.Occlusion.NONE,
                2, 2, 0, 10), "arista (1,0): lower opaco -> piso de fuentes en 1");

        SkyCanonical.compute(levels, SkyCanonical.Occlusion.NONE, 0, 0, 0, 3, 10, 3);
        assertEquals(15, levels.sky(2, 1, 2), "aire sobre el piso = fuente");
        assertEquals(15, levels.sky(2, 10, 2));
        assertEquals(0, levels.sky(2, 0, 2), "el piso opaco queda en 0 (15-15)");
        assertEquals(0, levels.sky(0, 0, 0));
    }

    @Test
    void openColumnHasNoSourceAndStaysDark() {
        SimpleLightLevels levels = new SimpleLightLevels(new Long2IntOpenHashMap());
        assertEquals(SkyCanonical.NO_SOURCE,
                SkyCanonical.lowestSourceY(levels, SkyCanonical.Occlusion.NONE, 5, 5, 0, 10));
        SkyCanonical.compute(levels, SkyCanonical.Occlusion.NONE, 0, 0, 0, 10, 10, 10);
        assertEquals(0, levels.sky(5, 5, 5), "mundo sin ninguna fuente = oscuro");
    }

    @Test
    void opaqueRegionHasNoInRegionSources() {
        Long2IntOpenHashMap map = new Long2IntOpenHashMap();
        box(map, 0, 0, 0, 10, 10, 10, 15); // opaco hasta el tope de la region
        SimpleLightLevels levels = new SimpleLightLevels(map);
        assertEquals(11, SkyCanonical.lowestSourceY(levels, SkyCanonical.Occlusion.NONE,
                5, 5, 0, 10), "arista virtual (11,10) -> piso sobre la region = sin fuentes");
        SkyCanonical.compute(levels, SkyCanonical.Occlusion.NONE, 0, 0, 0, 10, 10, 10);
        assertEquals(0, levels.sky(5, 5, 5));
    }

    @Test
    void underCeilingFringeIsFixedAndDeterministic() {
        Long2IntOpenHashMap map = new Long2IntOpenHashMap();
        box(map, 0, 0, 0, 10, 0, 10, 15);   // piso
        box(map, 3, 5, 0, 7, 5, 10, 15);    // techo x=3..7, todo z
        SimpleLightLevels levels = new SimpleLightLevels(map);

        assertEquals(6, SkyCanonical.lowestSourceY(levels, SkyCanonical.Occlusion.NONE,
                5, 5, 0, 10), "columna con techo: piso de fuentes sobre el techo");

        SkyCanonical.compute(levels, SkyCanonical.Occlusion.NONE, 0, 0, 0, 10, 10, 10);

        // La franja de B0 (superficie y=64-79, valores 13/14 vs 15) aqui es un
        // patron FIJO: decaimiento lateral bajo el techo, simetrico, por todos z.
        int[] expected = {15, 15, 15, 14, 13, 12, 13, 14, 15, 15, 15}; // x = 0..10
        for (int z = 0; z <= 10; z++) {
            for (int x = 0; x <= 10; x++) {
                for (int y = 1; y <= 4; y++) {
                    assertEquals(expected[x], levels.sky(x, y, z), "x=" + x + " y=" + y + " z=" + z);
                }
            }
        }
        assertEquals(0, levels.sky(5, 5, 5), "techo opaco = 0");
        assertEquals(15, levels.sky(5, 6, 5), "sobre el techo = fuente");
        assertEquals(15, levels.sky(5, 10, 5));
        assertEquals(0, levels.sky(5, 0, 5), "piso = 0");

        // Determinismo 1: segunda instancia con el mismo mundo -> bit-identico.
        SimpleLightLevels other = new SimpleLightLevels(copy(map));
        SkyCanonical.compute(other, SkyCanonical.Occlusion.NONE, 0, 0, 0, 10, 10, 10);
        for (int z = 0; z <= 10; z++) {
            for (int y = 0; y <= 10; y++) {
                for (int x = 0; x <= 10; x++) {
                    assertEquals(levels.sky(x, y, z), other.sky(x, y, z),
                            "misma entrada -> misma salida: " + x + "," + y + "," + z);
                }
            }
        }

        // Determinismo 2: basura inicial (cielo = 7 por todos lados) -> misma salida.
        for (int z = 0; z <= 10; z++) {
            for (int y = 0; y <= 10; y++) {
                for (int x = 0; x <= 10; x++) {
                    levels.setSky(x, y, z, 7);
                }
            }
        }
        SkyCanonical.compute(levels, SkyCanonical.Occlusion.NONE, 0, 0, 0, 10, 10, 10);
        for (int z = 0; z <= 10; z++) {
            for (int y = 0; y <= 10; y++) {
                for (int x = 0; x <= 10; x++) {
                    assertEquals(other.sky(x, y, z), levels.sky(x, y, z),
                            "from-scratch pisa basura: " + x + "," + y + "," + z);
                }
            }
        }
    }

    @Test
    void faceOcclusionBlocksWithZeroLightBlock() {
        Long2IntOpenHashMap map = new Long2IntOpenHashMap();
        box(map, 0, 0, 0, 10, 0, 10, 15);   // piso
        box(map, 6, 5, 0, 10, 5, 10, 15);   // techo pegado al borde derecho

        // Barrera de caras en el plano x=5|6 en AIRE (lightBlock 0): solo la
        // oclusion de caras puede bloquearla.
        SkyCanonical.Occlusion barrier =
                (fromX, fromY, fromZ, toX, toY, toZ, dir) ->
                        (dir == SkyCanonical.DIR_EAST && fromX == 5)
                                || (dir == SkyCanonical.DIR_WEST && fromX == 6);

        SimpleLightLevels levels = new SimpleLightLevels(map);
        SkyCanonical.compute(levels, barrier, 0, 0, 0, 10, 10, 10);
        assertEquals(15, levels.sky(5, 4, 5), "columna abierta intacta");
        for (int x = 6; x <= 10; x++) {
            for (int y = 1; y <= 4; y++) {
                assertEquals(0, levels.sky(x, y, 5),
                        "barrera de caras bloquea la entrada aunque lightBlock=0: "
                                + x + "," + y);
            }
        }
        assertEquals(15, levels.sky(6, 6, 5), "sobre el techo = fuente");

        // Control: el mismo mundo SIN la barrera recibe la luz lateral (15-1).
        SimpleLightLevels open = new SimpleLightLevels(copy(map));
        SkyCanonical.compute(open, SkyCanonical.Occlusion.NONE, 0, 0, 0, 10, 10, 10);
        assertEquals(14, open.sky(6, 4, 5), "sin barrera: 15-1 por la entrada lateral");
    }

    @Test
    void explicitLowestSourceYMatchesInternalScanAndFloodFills() {
        Long2IntOpenHashMap map = new Long2IntOpenHashMap();
        box(map, 0, 0, 0, 3, 0, 3, 15); // piso opaco en y=0
        SimpleLightLevels levels = new SimpleLightLevels(map);

        SkyCanonical.compute(levels, SkyCanonical.Occlusion.NONE, 0, 0, 0, 3, 10, 3);

        // Mismo mundo con pisos explicitos (todos = 1, igual que el escaneo).
        int[] explicit = new int[4 * 4];
        java.util.Arrays.fill(explicit, 1);
        SimpleLightLevels withArray = new SimpleLightLevels(copy(map));
        SkyCanonical.compute(withArray, SkyCanonical.Occlusion.NONE, explicit,
                0, 0, 0, 3, 10, 3);
        for (int z = 0; z <= 3; z++) {
            for (int y = 0; y <= 10; y++) {
                for (int x = 0; x <= 3; x++) {
                    assertEquals(levels.sky(x, y, z), withArray.sky(x, y, z),
                            "explicit == escaneo interno: " + x + "," + y + "," + z);
                }
            }
        }

        // Columna marcada NO_SOURCE (vecino ausente, caso B0) no siembra, pero
        // el flood desde la region cerrada la ilumina lateralmente: 15-1 = 14.
        int[] withHole = new int[4 * 4];
        java.util.Arrays.fill(withHole, 1);
        withHole[0] = SkyCanonical.NO_SOURCE; // columna (0,0)
        SimpleLightLevels holed = new SimpleLightLevels(copy(map));
        SkyCanonical.compute(holed, SkyCanonical.Occlusion.NONE, withHole,
                0, 0, 0, 3, 10, 3);
        assertEquals(14, holed.sky(0, 5, 0), "columna sin fuente se llena por flood");
        assertEquals(15, holed.sky(1, 5, 0), "vecina con fuente intacta");
    }
}
