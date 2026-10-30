// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.indirect;

import org.lwjgl.system.MemoryUtil;

/**
 * CPU-side accumulator for {@code DrawElementsIndirectCommand} records.
 *
 * <p>Pure memory logic with no OpenGL dependency: it owns an aligned native buffer of
 * 20-byte command records, tracks the write cursor ({@code count}) and enforces the
 * capacity bound. Extracted from {@link GlobalChunkGeometryBuffer} so the command
 * semantics can be unit-tested without a GL device (decision B2, 2026-08-12).</p>
 *
 * <p>Command layout (20 bytes, GL 4.3 {@code DrawElementsIndirectCommand}):</p>
 * <pre>
 *   +0  count         — index count per instance
 *   +4  instanceCount — 1 (one chunk per draw)
 *   +8  firstIndex    — INDEX COUNT, NOT a byte offset (B12: callers must pass /4)
 *   +12 baseVertex    — global vertex offset, not per-region
 *   +16 baseInstance  — source region id; decoded in shader via gl_BaseInstanceARB (B11)
 * </pre>
 */
// Extraído de GlobalChunkGeometryBuffer (B2) para testeabilidad sin GL.
// Invariantes blindados: overflow lanza IllegalStateException, reset() reutiliza
// el buffer sin dejar estado sucio (mutabilidad), firstIndex es index count (B12).
public final class IndirectCommandBuffer implements AutoCloseable {
    public static final int COMMAND_STRIDE = 20;

    private static final int ALIGNMENT = 32;

    private final long pCommandBuffer;
    private final int capacity;
    private int count;

    public IndirectCommandBuffer(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive: " + capacity);
        }

        this.capacity = capacity;
        this.pCommandBuffer = MemoryUtil.nmemAlignedAlloc(ALIGNMENT, (long) capacity * COMMAND_STRIDE);
        MemoryUtil.memSet(this.pCommandBuffer, 0x0, (long) capacity * COMMAND_STRIDE);
    }

    /**
     * Appends one command record at the current cursor position.
     *
     * <p>Semantics follow the GL 4.3 spec: {@code firstIndex} is an index count,
     * NOT a byte offset (B12), and {@code baseInstance} is only usable in the shader
     * via {@code gl_BaseInstanceARB}, since {@code gl_InstanceID} does not include it (B11).</p>
     *
     * @throws IllegalStateException if the buffer is full (capacity exceeded)
     */
    public void addCommand(int count, int firstIndex, int baseVertex, int baseInstance) {
        if (this.count >= this.capacity) {
            throw new IllegalStateException("Indirect command buffer overflow (capacity=" + this.capacity + ")");
        }

        long p = this.pCommandBuffer + (this.count * COMMAND_STRIDE);
        MemoryUtil.memPutInt(p + 0, count);
        MemoryUtil.memPutInt(p + 4, 1);
        MemoryUtil.memPutInt(p + 8, firstIndex);
        MemoryUtil.memPutInt(p + 12, baseVertex);
        MemoryUtil.memPutInt(p + 16, baseInstance);

        this.count++;
    }

    /**
     * Rewinds the write cursor to zero. The underlying memory is NOT cleared on purpose:
     * subsequent {@link #addCommand} calls overwrite the records in order, so stale data
     * beyond the new {@code count} is never read. Kept idempotent for mutability tests.
     */
    public void reset() {
        this.count = 0;
    }

    public int count() {
        return this.count;
    }

    public int capacity() {
        return this.capacity;
    }

    public long pointer() {
        return this.pCommandBuffer;
    }

    public boolean isEmpty() {
        return this.count == 0;
    }

    private boolean freed = false;

    public void free() {
        if (freed) return;
        freed = true;
        MemoryUtil.nmemAlignedFree(this.pCommandBuffer);
    }

    @Override
    public void close() {
        free();
    }
}
