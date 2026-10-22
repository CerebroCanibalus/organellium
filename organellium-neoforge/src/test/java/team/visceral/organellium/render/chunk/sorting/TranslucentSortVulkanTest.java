// [DELTA] Organellium (2026-10-22) - Module: neoforge
// GATE G1 del port de TRANSPARENCIA a Vulkan: la CLASIFICACION (NONE/STATIC/DYNAMIC) y la POLITICA
// de orden (ChunkBufferSorter.computeOrder, compartida con el camino GL) se prueban OFFLINE, sin
// juego y sin GPU: se arma un buffer con el formato REAL del terreno comprimido y se pregunta.
//
// Las cinco verdades que fija este test:
//   1. Todos los quads en el MISMO plano => NONE   (un vaso de agua: plan identidad, nunca se reordena)
//   2. Planos PARALELOS del mismo sentido => STATIC (se ordena una vez en el mallado)
//   3. Normales DISTINTAS => DYNAMIC               (agua + cristal: se reordena con la camara)
//   4. STATIC no depende de la camara / DYNAMIC si (esa es toda la diferencia que se cobra)
//   5. NONE => orden IDENTIDAD, y writeOrder escribe 6 indices por quad en INT y en SHORT (o_O)
package team.visceral.organellium.render.chunk.sorting;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.VertexBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.render.chunk.TranslucentQuadAnalyzer;
import team.visceral.organellium.render.chunk.compile.ChunkBufferSorter;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranslucentSortVulkanTest {

    private static final int VERTEX_SIZE = 20;          // CompressedVertexBuilder.VERTEX_SIZE
    private static final int VERTS_PER_QUAD = 4;
    private static final int QUAD_BYTES = VERTEX_SIZE * VERTS_PER_QUAD;

    private long buffer;

    @AfterEach
    void free() {
        if (this.buffer != 0L) {
            MemoryUtil.nmemFree(this.buffer);
            this.buffer = 0L;
        }
    }

    // ------------------------------------------------------------------ helpers

    private long alloc(int quads) {
        // nmemAlloc/nmemFree = la API de DIRECCIONES crudas de LWJGL (memAlloc/memFree son las de
        // Buffer). nmemAlloc(0) puede devolver NULL: se pide al menos 1 byte. (^-^)
        this.buffer = MemoryUtil.nmemAlloc(Math.max(1L, (long) quads * QUAD_BYTES));
        return this.buffer;
    }

    /** Escribe un vertice en el formato REAL: 3 shorts de posicion (escala 2048, offset -4). */
    private static void vertex(long buffer, int quad, int index, float x, float y, float z) {
        final long ptr = buffer + (long) quad * QUAD_BYTES + (long) index * VERTEX_SIZE;

        MemoryUtil.memPutShort(ptr + 0, (short) (x * VertexBuilder.CompressedVertexBuilder.POS_CONV_MUL
                + VertexBuilder.CompressedVertexBuilder.POS_OFFSET_CONV));
        MemoryUtil.memPutShort(ptr + 2, (short) (y * VertexBuilder.CompressedVertexBuilder.POS_CONV_MUL
                + VertexBuilder.CompressedVertexBuilder.POS_OFFSET_CONV));
        MemoryUtil.memPutShort(ptr + 4, (short) (z * VertexBuilder.CompressedVertexBuilder.POS_CONV_MUL
                + VertexBuilder.CompressedVertexBuilder.POS_OFFSET_CONV));
    }

    /** Quad horizontal (normal +/- Y) en el plano y = {@code y}, desde (x0, z0) de lado 1. */
    private static void horizontalQuad(long buffer, int quad, float x0, float y, float z0) {
        vertex(buffer, quad, 0, x0, y, z0);
        vertex(buffer, quad, 1, x0 + 1.0f, y, z0);
        vertex(buffer, quad, 2, x0 + 1.0f, y, z0 + 1.0f);
        vertex(buffer, quad, 3, x0, y, z0 + 1.0f);
    }

    /** Quad vertical (normal +/- X): es el "cristal" que rompe la coplanaridad. */
    private static void verticalQuad(long buffer, int quad, float x, float y0, float z0) {
        vertex(buffer, quad, 0, x, y0, z0);
        vertex(buffer, quad, 1, x, y0 + 1.0f, z0);
        vertex(buffer, quad, 2, x, y0 + 1.0f, z0 + 1.0f);
        vertex(buffer, quad, 3, x, y0, z0 + 1.0f);
    }

    /**
     * Coordenadas LOCALES de seccion (0..16): el formato comprimido guarda la posicion como
     * {@code short x*2048 - 8192} => el rango representable es [-12, 19.99]. Pasarse del rango
     * envuelve el short y el test mediria otra geometria (landmine medida al escribir esto). (o_O)
     */
    private static float gridX(int quad) {
        return (quad % 4) * 4.0f;
    }

    private static float gridZ(int quad) {
        return (quad / 4) * 4.0f;
    }

    private TranslucentQuadAnalyzer.SortState classify(int quads) {
        TranslucentSortVulkan sorter = new TranslucentSortVulkan();
        sorter.captureFromBuffer(this.buffer, quads * VERTS_PER_QUAD, CustomVertexFormat.COMPRESSED_TERRAIN);
        return sorter.finish();
    }

    // ------------------------------------------------------------------ 1..3

    @Test
    void quadsInTheSamePlaneNeedNoSorting() {
        final int quads = 12;
        long buffer = alloc(quads);

        for (int q = 0; q < quads; q++) {
            horizontalQuad(buffer, q, gridX(q), 0.0f, gridZ(q));
        }

        TranslucentQuadAnalyzer.SortState state = classify(quads);

        assertEquals(TranslucentQuadAnalyzer.Level.NONE, state.level(),
                "todos los quads en el mismo plano: no hace falta ordenar (ni index buffer)");
        assertArrayEquals(new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11},
                ChunkBufferSorter.computeOrder(state, quads, 0.0f, 10.0f, 0.0f),
                "NONE tiene que devolver el orden IDENTIDAD");
    }

    @Test
    void parallelPlanesAreStatic() {
        final int quads = 8;
        long buffer = alloc(quads);

        // Dos planos paralelos, MISMO sentido de normal => STATIC.
        for (int q = 0; q < quads; q++) {
            float y = (q % 2 == 0) ? 0.0f : 4.0f;
            horizontalQuad(buffer, q, gridX(q), y, gridZ(q));
        }

        TranslucentQuadAnalyzer.SortState state = classify(quads);

        assertEquals(TranslucentQuadAnalyzer.Level.STATIC, state.level(),
                "planos paralelos del mismo sentido: se ordena UNA vez en el mallado");
        assertTrue(state.centers() != null && state.centers().length == quads * 3, "STATIC guarda centros");
    }

    @Test
    void distinctNormalsAreDynamic() {
        final int quads = 6;
        long buffer = alloc(quads);

        for (int q = 0; q < quads - 1; q++) {
            horizontalQuad(buffer, q, gridX(q), 0.0f, gridZ(q));
        }
        verticalQuad(buffer, quads - 1, 0.0f, 0.0f, 0.0f);

        TranslucentQuadAnalyzer.SortState state = classify(quads);

        assertEquals(TranslucentQuadAnalyzer.Level.DYNAMIC, state.level(),
                "agua + cristal en la misma seccion: el orden cambia con la camara");
    }

    // ------------------------------------------------------------------ 4

    @Test
    void staticOrderDoesNotDependOnTheCamera() {
        final int quads = 4;
        long buffer = alloc(quads);

        for (int q = 0; q < quads; q++) {
            horizontalQuad(buffer, q, gridX(q), (q % 2 == 0) ? 0.0f : 6.0f, gridZ(q));
        }

        TranslucentQuadAnalyzer.SortState state = classify(quads);
        assertEquals(TranslucentQuadAnalyzer.Level.STATIC, state.level());

        int[] above = ChunkBufferSorter.computeOrder(state, quads, 0.0f, 40.0f, 0.0f);
        int[] below = ChunkBufferSorter.computeOrder(state, quads, 0.0f, -40.0f, 0.0f);

        assertArrayEquals(above, below,
                "STATIC se ordena por PROYECCION sobre la normal compartida: la camara no lo cambia");
    }

    @Test
    void dynamicOrderFlipsWithTheCamera() {
        final int quads = 3;
        long buffer = alloc(quads);

        horizontalQuad(buffer, 0, 0.0f, 0.0f, 0.0f);
        horizontalQuad(buffer, 1, 0.0f, 5.0f, 0.0f);
        verticalQuad(buffer, 2, 4.0f, 2.0f, 0.0f);

        TranslucentQuadAnalyzer.SortState state = classify(quads);
        assertEquals(TranslucentQuadAnalyzer.Level.DYNAMIC, state.level());

        int[] fromAbove = ChunkBufferSorter.computeOrder(state, quads, 0.0f, 10.0f, 0.0f);
        int[] fromBelow = ChunkBufferSorter.computeOrder(state, quads, 0.0f, -10.0f, 0.0f);

        // Se dibuja de LEJOS a CERCA => al pasar la camara al otro lado, el orden se invierte.
        assertArrayEquals(new int[]{fromAbove[2], fromAbove[1], fromAbove[0]}, fromBelow,
                "DYNAMIC tiene que reaccionar a la camara (era todo el motivo del re-sort)");
    }

    // ------------------------------------------------------------------ 5

    @Test
    void compactForStorageDropsCentersOnlyWhenTheyAreNotNeeded() {
        final int quads = 4;

        long buffer = alloc(quads);
        for (int q = 0; q < quads; q++) {
            horizontalQuad(buffer, q, gridX(q), (q % 2 == 0) ? 0.0f : 3.0f, gridZ(q));
        }

        TranslucentQuadAnalyzer.SortState stat = classify(quads);
        assertEquals(TranslucentQuadAnalyzer.Level.STATIC, stat.level());
        assertNotNull(stat.centers(), "STATIC recien clasificado conserva los centros (los usa el orden)");

        TranslucentQuadAnalyzer.SortState compact = stat.compactForStorage();
        assertNull(compact.centers(),
                "un STATIC ya compactado no arrastra centros (el orden esta escrito en el index buffer)");

        MemoryUtil.nmemFree(buffer);
        this.buffer = 0L;

        buffer = alloc(quads);
        for (int q = 0; q < quads - 1; q++) {
            horizontalQuad(buffer, q, gridX(q), 0.0f, gridZ(q));
        }
        verticalQuad(buffer, quads - 1, 0.0f, 0.0f, 0.0f);

        TranslucentQuadAnalyzer.SortState dynamic = classify(quads);
        assertEquals(TranslucentQuadAnalyzer.Level.DYNAMIC, dynamic.level());
        assertNotNull(dynamic.compactForStorage().centers(),
                "DYNAMIC CONSERVA los centros: es lo unico con lo que se puede reordenar");
    }

    @Test
    void writeOrderWritesSixIndicesPerQuad() {
        final int quads = 3;
        final int[] order = new int[]{2, 0, 1};

        long ptr = MemoryUtil.nmemAlloc((long) quads * 6 * Integer.BYTES);
        try {
            ChunkBufferSorter.writeOrder(ptr, order, VertexFormat.IndexType.INT);

            int[] expected = new int[quads * 6];
            for (int i = 0; i < quads; i++) {
                int base = order[i] * 4;
                expected[i * 6 + 0] = base + 0;
                expected[i * 6 + 1] = base + 1;
                expected[i * 6 + 2] = base + 2;
                expected[i * 6 + 3] = base + 2;
                expected[i * 6 + 4] = base + 3;
                expected[i * 6 + 5] = base + 0;
            }

            for (int i = 0; i < expected.length; i++) {
                assertEquals(expected[i], MemoryUtil.memGetInt(ptr + (long) i * Integer.BYTES),
                        "indice " + i + " del plan INT");
            }
        } finally {
            MemoryUtil.nmemFree(ptr);
        }

        // SHORT: el terreno bindea UINT16 y el writer escribe ints a stride 2; sobreviven los 2
        // bytes bajos. Se comprueba LEYENDO shorts, no razonando (era el riesgo #4 del diseno). (o_O)
        final int[] corners = {0, 1, 2, 2, 3, 0};
        long shortPtr = MemoryUtil.nmemAlloc((long) quads * 6 * Short.BYTES);
        try {
            ChunkBufferSorter.writeOrder(shortPtr, order, VertexFormat.IndexType.SHORT);

            for (int i = 0; i < quads * 6; i++) {
                int expected = (order[i / 6] * 4) + corners[i % 6];
                assertEquals((short) expected, MemoryUtil.memGetShort(shortPtr + (long) i * Short.BYTES),
                        "indice " + i + " del plan SHORT");
            }
        } finally {
            MemoryUtil.nmemFree(shortPtr);
        }
    }

    @Test
    void emptyStateIsNoneAndIdentity() {
        assertEquals(TranslucentQuadAnalyzer.Level.NONE, classify(0).level(),
                "sin geometria no hay nada que ordenar");

        TranslucentQuadAnalyzer.SortState synthetic =
                new TranslucentQuadAnalyzer.SortState(TranslucentQuadAnalyzer.Level.NONE, null, null, null);

        assertArrayEquals(new int[]{0, 1, 2}, ChunkBufferSorter.computeOrder(synthetic, 3, 0.0f, 0.0f, 0.0f));
        assertArrayEquals(new int[]{0, 1}, ChunkBufferSorter.computeOrder(null, 2, 0.0f, 0.0f, 0.0f));
        assertEquals(0, ChunkBufferSorter.computeOrder(null, 0, 0.0f, 0.0f, 0.0f).length);
    }
}
