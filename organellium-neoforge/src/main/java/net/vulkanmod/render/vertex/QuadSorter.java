// [DELTA] Organellium (2026-10-22): fachada del ordenador de translucidos. El ALGORITMO (analizador
// NONE/STATIC/DYNAMIC + la politica de orden) vive en nuestro arbol
// (team.visceral.organellium.render.chunk.sorting.TranslucentSortVulkan) y la politica de orden es
// COMPARTIDA con el camino GL (ChunkBufferSorter.computeOrder) para que los dos backends no puedan
// divergir. Este archivo se queda como puente para que el vendor se pueda re-mergear desde
// volcanic-upstream sin conflicto de algoritmo. (o_O)
package net.vulkanmod.render.vertex;

import com.mojang.blaze3d.vertex.VertexFormat;
import org.jetbrains.annotations.Nullable;
import team.visceral.organellium.render.chunk.TranslucentQuadAnalyzer;
import team.visceral.organellium.render.chunk.compile.ChunkBufferSorter;
import team.visceral.organellium.render.chunk.sorting.TranslucentSortVulkan;

public class QuadSorter {

    private final TranslucentSortVulkan impl = new TranslucentSortVulkan();

    private float sortX = Float.NaN;
    private float sortY = Float.NaN;
    private float sortZ = Float.NaN;
    private int vertexCount;

    /** Estado ya cerrado: la captura del analizador se CONSUME al cerrarla (devuelve y limpia). */
    @Nullable
    private SortState state;

    public void setQuadSortOrigin(float x, float y, float z) {
        this.sortX = x;
        this.sortY = y;
        this.sortZ = z;
    }

    /**
     * Captura los quads del batch (post-paso sobre la memoria del builder: mismo puntero y mismo
     * conteo que antes, sin allocar un objeto por quad). (^-^)
     */
    public void setupQuadSortingPoints(long bufferPtr, int vertexCount, VertexFormat format) {
        this.vertexCount = vertexCount;
        this.impl.captureFromBuffer(bufferPtr, vertexCount, format);
        this.state = null;
    }

    public SortState getSortState() {
        if (this.state == null) {
            this.state = new SortState(this.vertexCount, this.impl.finish());
        }

        return this.state;
    }

    public void restoreSortState(QuadSorter.SortState sortState) {
        this.vertexCount = sortState.vertexCount;
        this.state = sortState;
        this.impl.reset();
    }

    /**
     * NUNCA se puede saltar el index buffer en TRANSLUCENT: el dibujo bindea el index buffer del
     * ChunkArea (DrawBuffers.bindBuffers) y un firstIndex == -1 leeria indices ajenos. Lo que NONE
     * ahorra es el REORDENADO por frame, no el buffer. (o_O)
     *
     * <p>Queda el plan de orden: lo escribe putSortedQuadIndices con la politica compartida.
     */
    public void putSortedQuadIndices(TerrainBufferBuilder bufferBuilder, VertexFormat.IndexType indexType) {
        final int quadCount = this.vertexCount >> 2;

        final int[] order = ChunkBufferSorter.computeOrder(
                this.state == null ? null : this.state.impl, quadCount, this.sortX, this.sortY, this.sortZ);

        ChunkBufferSorter.writeOrder(bufferBuilder.getPtr(), order, indexType);
    }

    public static class SortState {
        final int vertexCount;

        /** [DELTA] el estado del analizador (NONE/STATIC/DYNAMIC + centros + normal compartida). */
        final TranslucentQuadAnalyzer.SortState impl;

        SortState(int vertexCount, TranslucentQuadAnalyzer.SortState impl) {
            this.vertexCount = vertexCount;
            this.impl = impl;
        }

        /** true solo si el orden CAMBIA con la camara => lo unico que se reordena por frame. */
        public boolean requiresDynamicSorting() {
            return this.impl.requiresDynamicSorting();
        }

        /**
         * Suelta los centros que ya no hacen falta (NONE/STATIC): el estado retenido por seccion
         * baja a cero para esos niveles. El orden STATIC ya esta escrito en el index buffer. (^-^)
         */
        public SortState compactForStorage() {
            return new SortState(this.vertexCount, this.impl.compactForStorage());
        }
    }
}
