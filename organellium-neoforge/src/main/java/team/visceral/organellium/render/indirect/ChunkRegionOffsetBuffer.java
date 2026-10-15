// [DELTA] Organellium (2026-08-28) - Module: neoforge
// [PENDIENTE] ADR 0014 (U2/U3): cerebro portable SIN CABLEAR - ver AGENTS.md > COMPONENTES SIN CABLEAR
package team.visceral.organellium.render.indirect;

import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.render.gl.buffer.GlBufferUsage;
import team.visceral.organellium.render.gl.buffer.GlMutableBuffer;
import team.visceral.organellium.render.gl.device.CommandList;
import team.visceral.organellium.render.chunk.region.RenderRegion;
import team.visceral.organellium.render.viewport.CameraTransform;

import java.nio.ByteBuffer;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Per-frame SSBO that stores the world-space origin of each visible {@link RenderRegion}.
 *
 * <p>The vertex shader indexes this buffer with {@code gl_BaseInstance} to replace the old per-region
 * {@code u_RegionOffset} uniform. This allows a single indirect draw call to cover geometry from many regions.</p>
 */
// Traduce la región origen (baseInstance) de cada chunk para que el shader
// decodifique la traslación correcta en gl_BaseInstanceARB (ver B11).
public class ChunkRegionOffsetBuffer {
    public static final int BINDING_POINT = 0;
    private static final int ELEMENTS_PER_REGION = 4; // vec3 origin + padding
    private static final int BYTES_PER_REGION = ELEMENTS_PER_REGION * Float.BYTES;

    private final GlMutableBuffer buffer;

    private int capacityInRegions;
    private final Map<RenderRegion, Integer> regionToIndex = new IdentityHashMap<>();

    public ChunkRegionOffsetBuffer(CommandList commandList) {
        this.buffer = commandList.createMutableBuffer();
        this.capacityInRegions = 256;
        commandList.allocateStorage(this.buffer, (long) this.capacityInRegions * BYTES_PER_REGION, GlBufferUsage.DYNAMIC_DRAW);
    }

    /**
     * Rebuilds the SSBO for the current frame and returns a map from region to {@code baseInstance} index.
     *
     * <p>The stored offsets are camera-relative, matching the legacy {@code u_RegionOffset} uniform. The shader
     * adds the section-local translation on top of this to obtain view-space positions.</p>
     */
    public Map<RenderRegion, Integer> update(Iterable<RenderRegion> visibleRegions, CommandList commandList, CameraTransform camera) {
        this.regionToIndex.clear();

        int count = 0;
        for (RenderRegion ignored : visibleRegions) {
            count++;
        }

        if (count == 0) {
            return this.regionToIndex;
        }

        ensureCapacity(commandList, count);

        long pData = MemoryUtil.nmemAlloc((long) count * BYTES_PER_REGION);
        try {
            int index = 0;
            for (RenderRegion region : visibleRegions) {
                this.regionToIndex.put(region, index);

                long pEntry = pData + (index * BYTES_PER_REGION);
                MemoryUtil.memPutFloat(pEntry + 0L, getCameraTranslation(region.getOriginX(), camera.intX, camera.fracX));
                MemoryUtil.memPutFloat(pEntry + 4L, getCameraTranslation(region.getOriginY(), camera.intY, camera.fracY));
                MemoryUtil.memPutFloat(pEntry + 8L, getCameraTranslation(region.getOriginZ(), camera.intZ, camera.fracZ));
                MemoryUtil.memPutFloat(pEntry + 12L, 0.0f);

                index++;
            }

            commandList.uploadData(this.buffer, MemoryUtil.memByteBuffer(pData, count * BYTES_PER_REGION), GlBufferUsage.DYNAMIC_DRAW);
        } finally {
            MemoryUtil.nmemFree(pData);
        }

        return this.regionToIndex;
    }

    private static float getCameraTranslation(int chunkBlockPos, int cameraBlockPos, float cameraPos) {
        return (chunkBlockPos - cameraBlockPos) - cameraPos;
    }

    public void ensureCapacity(CommandList commandList, int regionCount) {
        if (regionCount <= this.capacityInRegions) {
            return;
        }

        int newCapacity = Math.max(this.capacityInRegions * 2, regionCount);
        commandList.allocateStorage(this.buffer, (long) newCapacity * BYTES_PER_REGION, GlBufferUsage.DYNAMIC_DRAW);
        this.capacityInRegions = newCapacity;
    }

    public void bind() {
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, BINDING_POINT, this.buffer.handle());
    }

    public void unbind() {
        GL43C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, BINDING_POINT, 0);
    }

    public void delete(CommandList commandList) {
        commandList.deleteBuffer(this.buffer);
    }
}
