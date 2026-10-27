// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.chunk.compile;

import com.google.common.primitives.Floats;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.ints.IntArrays;
import team.visceral.organellium.common.util.NativeBuffer;
import team.visceral.organellium.render.chunk.TranslucentQuadAnalyzer;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.util.BitSet;

public class ChunkBufferSorter {
    private static final int ELEMENTS_PER_PRIMITIVE = 6;
    private static final int VERTICES_PER_PRIMITIVE = 4;

    private static final int FAKE_STATIC_CAMERA_OFFSET = 1000;

    public static int getIndexBufferSize(int numPrimitives) {
        return numPrimitives * ELEMENTS_PER_PRIMITIVE * 4;
    }

    public static NativeBuffer generateSimpleIndexBuffer(NativeBuffer indexBuffer, int numPrimitives, int offset) {
        int minimumRequiredBufferSize = getIndexBufferSize(numPrimitives) + (offset * 4);
        if(indexBuffer.getLength() < minimumRequiredBufferSize) {
            throw new IllegalStateException("Given index buffer has length " + indexBuffer.getLength() + " but we need " + minimumRequiredBufferSize);
        }
        long ptr = MemoryUtil.memAddress(indexBuffer.getDirectBuffer()) + (offset * 4L);

        for (int primitiveIndex = 0; primitiveIndex < numPrimitives; primitiveIndex++) {
            int indexOffset = primitiveIndex * ELEMENTS_PER_PRIMITIVE;
            int vertexOffset = primitiveIndex * VERTICES_PER_PRIMITIVE;

            MemoryUtil.memPutInt(ptr + (indexOffset + 0) * 4, vertexOffset + 0);
            MemoryUtil.memPutInt(ptr + (indexOffset + 1) * 4, vertexOffset + 1);
            MemoryUtil.memPutInt(ptr + (indexOffset + 2) * 4, vertexOffset + 2);

            MemoryUtil.memPutInt(ptr + (indexOffset + 3) * 4, vertexOffset + 2);
            MemoryUtil.memPutInt(ptr + (indexOffset + 4) * 4, vertexOffset + 3);
            MemoryUtil.memPutInt(ptr + (indexOffset + 5) * 4, vertexOffset + 0);
        }

        return indexBuffer;
    }

    private static NativeBuffer generateIndexBuffer(NativeBuffer indexBuffer, int[] primitiveMapping) {
        int bufferSize = getIndexBufferSize(primitiveMapping.length);
        if(indexBuffer.getLength() != bufferSize) {
            throw new IllegalStateException("Given index buffer has length " + indexBuffer.getLength() + " but we expected " + bufferSize);
        }
        long ptr = MemoryUtil.memAddress(indexBuffer.getDirectBuffer());

        for (int primitiveIndex = 0; primitiveIndex < primitiveMapping.length; primitiveIndex++) {
            int indexOffset = primitiveIndex * ELEMENTS_PER_PRIMITIVE;

            // Map to the desired primitive
            int vertexOffset = primitiveMapping[primitiveIndex] * VERTICES_PER_PRIMITIVE;

            MemoryUtil.memPutInt(ptr + (indexOffset + 0) * 4, vertexOffset + 0);
            MemoryUtil.memPutInt(ptr + (indexOffset + 1) * 4, vertexOffset + 1);
            MemoryUtil.memPutInt(ptr + (indexOffset + 2) * 4, vertexOffset + 2);

            MemoryUtil.memPutInt(ptr + (indexOffset + 3) * 4, vertexOffset + 2);
            MemoryUtil.memPutInt(ptr + (indexOffset + 4) * 4, vertexOffset + 3);
            MemoryUtil.memPutInt(ptr + (indexOffset + 5) * 4, vertexOffset + 0);
        }

        return indexBuffer;
    }

    private static void buildStaticDistanceArray(float[] centers, float[] distanceArray, float x, float y, float z,
                                                 float normX, float normY, float normZ, int quadCount, BitSet normalSigns) {
        for (int quadIdx = 0; quadIdx < quadCount; ++quadIdx) {
            int centerIdx = quadIdx * 3;

            // Compute distance using projection of vector from camera->quad center onto shared normal, flipped by sign
            // to accommodate backwards-facing quads in the same plane extensions

            float qX = centers[centerIdx + 0] - x;
            float qY = centers[centerIdx + 1] - y;
            float qZ = centers[centerIdx + 2] - z;

            distanceArray[quadIdx] = (normX * qX + normY * qY + normZ * qZ) * (normalSigns.get(quadIdx) ? 1 : -1);
        }
    }

    private static void buildDynamicDistanceArray(float[] centers, float[] distanceArray, int quadCount, float x,
                                                  float y, float z) {
        // Sort using distance to camera directly
        for (int quadIdx = 0; quadIdx < quadCount; ++quadIdx) {
            int centerIdx = quadIdx * 3;

            float qX = centers[centerIdx + 0] - x;
            float qY = centers[centerIdx + 1] - y;
            float qZ = centers[centerIdx + 2] - z;
            distanceArray[quadIdx] = qX * qX + qY * qY + qZ * qZ;
        }
    }

    /**
     * [DELTA] Organellium (2026-10-22) - LA POLITICA DE ORDEN EN UN SOLO SITIO.
     *
     * <p>Devuelve el PLAN DE ORDEN (indices de quad, de lejos a cerca) a partir del estado que
     * produce {@link TranslucentQuadAnalyzer}. Lo usan los DOS caminos: el GL/Embeddium
     * ({@link #sort}) y el de Vulkan ({@code net.vulkanmod.render.vertex.QuadSorter}).
     * Una sola definicion => los dos backends no pueden divergir. (o_O)
     *
     * <p>Sin estado, {@code NONE} o datos incoherentes: orden IDENTIDAD (el que ya trae el
     * buffer secuencial). Nunca lanza: en el camino caliente un fallo de datos no puede
     * tumbar el mallado. (^-^)
     */
    public static int[] computeOrder(@Nullable TranslucentQuadAnalyzer.SortState chunkData, int quadCount,
                                     float x, float y, float z) {
        int[] indicesArray = new int[quadCount];
        for (int quadIdx = 0; quadIdx < quadCount; ++quadIdx) {
            indicesArray[quadIdx] = quadIdx;
        }

        if (chunkData == null || quadCount == 0 || chunkData.level() == TranslucentQuadAnalyzer.Level.NONE) {
            return indicesArray;
        }

        // Un estado COMPACTADO (STATIC sin centros, ver compactForStorage) ya tiene su orden
        // escrito en el buffer => identidad, sin tocar nada. (o_o)
        float[] centers = chunkData.centers();
        if (centers == null || centers.length / 3 < quadCount) {
            return indicesArray;
        }

        float[] distanceArray = new float[quadCount];

        if (chunkData.level() == TranslucentQuadAnalyzer.Level.STATIC) {
            buildStaticDistanceArray(centers, distanceArray,
                    centers[0] + chunkData.sharedNormal().x * FAKE_STATIC_CAMERA_OFFSET,
                    centers[1] + chunkData.sharedNormal().y * FAKE_STATIC_CAMERA_OFFSET,
                    centers[2] + chunkData.sharedNormal().z * FAKE_STATIC_CAMERA_OFFSET,
                    chunkData.sharedNormal().x,
                    chunkData.sharedNormal().y,
                    chunkData.sharedNormal().z,
                    quadCount,
                    chunkData.normalSigns());
        } else {
            buildDynamicDistanceArray(centers, distanceArray, quadCount, x, y, z);
        }

        // Descendente por distancia: el primero que se dibuja es el mas LEJANO. (^o^)
        IntArrays.mergeSort(indicesArray, (a, b) -> Floats.compare(distanceArray[b], distanceArray[a]));

        return indicesArray;
    }

    /**
     * [DELTA] Organellium (2026-10-22) - escribe el plan de orden como INDICES de triangulos
     * (6 por quad) en un puntero nativo. Mismo contrato que
     * {@code QuadSorter.putSortedQuadIndices}: se avanza {@code indexType.bytes} por indice, pero
     * se escribe un {@code int} (con indexType SHORT solo sobreviven los 2 bytes bajos: es el
     * comportamiento que el terreno UINT16 espera; NO cambiar a memPutShort sin medir). (o_O)
     */
    public static void writeOrder(long ptr, int[] order, VertexFormat.IndexType indexType) {
        final int size = indexType.bytes;

        for (int i = 0; i < order.length; ++i) {
            final int baseVertex = order[i] * VERTICES_PER_PRIMITIVE;

            MemoryUtil.memPutInt(ptr + (size * 0L), baseVertex + 0);
            MemoryUtil.memPutInt(ptr + (size * 1L), baseVertex + 1);
            MemoryUtil.memPutInt(ptr + (size * 2L), baseVertex + 2);
            MemoryUtil.memPutInt(ptr + (size * 3L), baseVertex + 2);
            MemoryUtil.memPutInt(ptr + (size * 4L), baseVertex + 3);
            MemoryUtil.memPutInt(ptr + (size * 5L), baseVertex + 0);

            ptr += (long) size * ELEMENTS_PER_PRIMITIVE;
        }
    }

    public static NativeBuffer sort(NativeBuffer indexBuffer, @Nullable TranslucentQuadAnalyzer.SortState chunkData, float x, float y, float z) {
        // Camino GL (legacy): intacto. Solo delega la POLITICA en computeOrder. (^-^)
        if (chunkData == null || chunkData.level() == TranslucentQuadAnalyzer.Level.NONE || chunkData.centers() == null) {
            return indexBuffer;
        }

        int quadCount = chunkData.centers().length / 3;
        if (quadCount < 1) {
            return indexBuffer;
        }

        return generateIndexBuffer(indexBuffer, computeOrder(chunkData, quadCount, x, y, z));
    }
}
