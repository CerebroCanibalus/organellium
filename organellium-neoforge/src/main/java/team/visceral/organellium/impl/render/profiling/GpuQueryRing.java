package team.visceral.organellium.impl.render.profiling;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL33C;

import java.nio.IntBuffer;
import java.util.Arrays;

/**
 * A ring buffer of GPU timestamp query pairs used to measure GPU elapsed time.
 * <p>
 * Unlike {@code GL_TIME_ELAPSED}, {@code GL_TIMESTAMP} queries do not have a
 * single active-query-per-target limitation, so multiple phases can overlap
 * safely. Each phase allocates one slot containing a start query and an end
 * query; when both results are available, the difference is reported as the
 * phase duration.
 */
// [DELTA] — Módulo Profiling: anillo de GL timer queries para medir tiempo GPU.
public class GpuQueryRing {
    private static final int SLOT_COUNT = 64;

    private final int[] startQueries = new int[SLOT_COUNT];
    private final int[] endQueries = new int[SLOT_COUNT];
    private final State[] states = new State[SLOT_COUNT];
    private final String[] phaseNames = new String[SLOT_COUNT];
    private final long[] issuedFrames = new long[SLOT_COUNT];

    private long currentFrame;
    private int readCursor;
    private int writeCursor;
    private boolean available;

    private enum State {
        FREE, ACTIVE, PENDING
    }

    public GpuQueryRing() {
        Arrays.fill(this.states, State.FREE);

        try {
            // LWJGL requires a DIRECT native buffer for OpenGL; a heap IntBuffer will crash on some drivers.
            IntBuffer buffer = BufferUtils.createIntBuffer(SLOT_COUNT * 2);
            GL33C.glGenQueries(buffer);

            for (int i = 0; i < SLOT_COUNT; i++) {
                this.startQueries[i] = buffer.get(i * 2);
                this.endQueries[i] = buffer.get(i * 2 + 1);
            }

            this.available = true;
        } catch (Throwable t) {
            this.available = false;
        }
    }

    public boolean isAvailable() {
        return this.available;
    }

    public void nextFrame() {
        this.currentFrame++;
        this.writeCursor = 0;
    }

    /**
     * Issues a start timestamp query for the given phase. Returns a handle that must be passed to
     * {@link #end(int)}. If no slots are available, returns {@code -1}.
     */
    public int start(String phase) {
        if (!this.available) {
            return -1;
        }

        int index = acquireWriteSlot();
        if (index < 0) {
            return -1;
        }

        this.states[index] = State.ACTIVE;
        this.phaseNames[index] = phase;
        this.issuedFrames[index] = this.currentFrame;
        GL33C.glQueryCounter(this.startQueries[index], GL33C.GL_TIMESTAMP);
        return index;
    }

    /**
     * Issues an end timestamp query for the phase started with {@link #start(String)}.
     */
    public void end(int handle) {
        if (!this.available || handle < 0 || handle >= SLOT_COUNT) {
            return;
        }

        if (this.states[handle] != State.ACTIVE) {
            return;
        }

        GL33C.glQueryCounter(this.endQueries[handle], GL33C.GL_TIMESTAMP);
        this.states[handle] = State.PENDING;
    }

    /**
     * Checks pending slots and returns the first ready result, or {@code null} if none is ready.
     * Call this frequently (e.g. once per frame) to avoid query pile-up.
     */
    public GpuTimeSample collectReadyQueries() {
        if (!this.available) {
            return null;
        }

        // Scan all pending slots (cheap: 64 iterations) so a single slow query does not
        // head-of-line block later, unrelated queries.
        for (int i = 0; i < SLOT_COUNT; i++) {
            int index = (this.readCursor + i) % SLOT_COUNT;

            if (this.states[index] != State.PENDING) {
                continue;
            }

            int startAvailable = GL33C.glGetQueryObjecti(this.startQueries[index], GL33C.GL_QUERY_RESULT_AVAILABLE);
            if (startAvailable == GL33C.GL_FALSE) {
                continue;
            }

            int endAvailable = GL33C.glGetQueryObjecti(this.endQueries[index], GL33C.GL_QUERY_RESULT_AVAILABLE);
            if (endAvailable == GL33C.GL_FALSE) {
                continue;
            }

            long startNanos = GL33C.glGetQueryObjecti64(this.startQueries[index], GL33C.GL_QUERY_RESULT);
            long endNanos = GL33C.glGetQueryObjecti64(this.endQueries[index], GL33C.GL_QUERY_RESULT);
            long duration = endNanos - startNanos;

            this.states[index] = State.FREE;
            this.readCursor = (index + 1) % SLOT_COUNT;

            return new GpuTimeSample(this.phaseNames[index], Math.max(0L, duration));
        }

        return null;
    }

    public void delete() {
        if (!this.available) {
            return;
        }

        try {
            IntBuffer buffer = BufferUtils.createIntBuffer(SLOT_COUNT * 2);
            for (int i = 0; i < SLOT_COUNT; i++) {
                buffer.put(this.startQueries[i]);
                buffer.put(this.endQueries[i]);
            }
            buffer.flip();
            GL33C.glDeleteQueries(buffer);
        } catch (Throwable ignored) {
        }

        this.available = false;
    }

    private int acquireWriteSlot() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            int index = (this.writeCursor + i) % SLOT_COUNT;

            if (this.states[index] == State.FREE) {
                this.writeCursor = (index + 1) % SLOT_COUNT;
                return index;
            }
        }

        return -1;
    }

    public record GpuTimeSample(String phase, long nanos) {
    }
}
