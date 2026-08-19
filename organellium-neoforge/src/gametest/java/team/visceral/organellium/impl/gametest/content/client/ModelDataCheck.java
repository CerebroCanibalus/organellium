package team.visceral.organellium.impl.gametest.content.client;

import java.util.concurrent.atomic.AtomicLong;

// [DELTA] — F8.4.1: thread-safe collector for TestModel diagnostics.
//
// The meshing pipeline runs on multiple worker threads (Cauce / IndirectDraw
// chunk build pool), so the counters must be atomic. This collector replaces
// the old hard-crash behaviour: instead of throwing when model data is not
// threaded correctly, TestModel records the outcome here. Tests or logging can
// inspect the counters without the GameTest batch aborting.
public final class ModelDataCheck {
    private static final AtomicLong GET_MODEL_DATA_OK = new AtomicLong();
    private static final AtomicLong GET_MODEL_DATA_FAIL = new AtomicLong();
    private static final AtomicLong GET_MODEL_DATA_SKIPPED = new AtomicLong();
    private static final AtomicLong GET_QUADS_OK = new AtomicLong();
    private static final AtomicLong GET_QUADS_FAIL = new AtomicLong();

    private ModelDataCheck() {
    }

    public static void recordGetModelData(boolean ok) {
        (ok ? GET_MODEL_DATA_OK : GET_MODEL_DATA_FAIL).incrementAndGet();
    }

    public static void recordGetModelDataSkipped() {
        GET_MODEL_DATA_SKIPPED.incrementAndGet();
    }

    public static void recordGetQuads(boolean ok) {
        (ok ? GET_QUADS_OK : GET_QUADS_FAIL).incrementAndGet();
    }

    public static long getModelDataFailures() {
        return GET_MODEL_DATA_FAIL.get();
    }

    public static long getModelDataSkipped() {
        return GET_MODEL_DATA_SKIPPED.get();
    }

    public static long getQuadsFailures() {
        return GET_QUADS_FAIL.get();
    }

    /** Reset all counters. Call at the start of a test that wants a clean slate. */
    public static void reset() {
        GET_MODEL_DATA_OK.set(0);
        GET_MODEL_DATA_FAIL.set(0);
        GET_MODEL_DATA_SKIPPED.set(0);
        GET_QUADS_OK.set(0);
        GET_QUADS_FAIL.set(0);
    }

    public static String summary() {
        return String.format(
                "ModelData getModelData[ok=%d fail=%d skipped=%d] | getQuads[ok=%d fail=%d]",
                GET_MODEL_DATA_OK.get(), GET_MODEL_DATA_FAIL.get(), GET_MODEL_DATA_SKIPPED.get(),
                GET_QUADS_OK.get(), GET_QUADS_FAIL.get());
    }
}
