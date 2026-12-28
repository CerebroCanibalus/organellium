package net.vulkanmod.render.optimization;

import net.vulkanmod.render.chunk.build.TaskDispatcher;

/**
 * [DELTA] (2026-10-29) GOBERNADOR UNICO POR DEADLINE.
 *
 * <p><b>Por que se reescribio</b>: antes habia TRES gobernadores con unidades distintas y sin
 * objetivo comun — encolar reconstrucciones (12-28 por frame, CONTEO), drenar resultados (5 por
 * frame, CONTEO, mas 1-5 ms de TIEMPO) y el tope de 128 resultados que bloquea a los workers. Manda
 * el mas pequeno, y el resultado se midio con un `fill` de 845 bloques en el mismo escenario:</p>
 *
 * <pre>
 *   fabrica (5/frame + 1-5 ms)          p50 7.545 ms   18,6 s acumulados
 *   + piso de conteo (10)               p50 1.435 ms    7,0 s
 *   + piso de tiempo (4 ms)             p50   435 ms    1,8 s
 *   sin tope de conteo NI de tiempo     p50    55 ms    0,57 s   (frame clavado en 16,7 ms)
 * </pre>
 *
 * <p>O sea: <b>el trabajo no era el problema, el gobernador si</b>. La holgura existia y el control
 * por conteo no la dejaba usar. Aqui el reloj es el unico criterio y el conteo baja a TECHO de
 * seguridad. Regla que sale de la medicion: <b>con atraso, el drenaje NUNCA se estrangula</b> — es
 * realimentacion positiva (frame largo -> drenar menos -> mas atraso -> frame largo).</p>
 */
public final class AdaptiveChunkUploadBudget {

    private static final float CALM_FRAME_MS = 16.7f;
    private static final float SPIKE_FRAME_MS = 33.3f;
    private static final float EXTREME_FRAME_MS = 66.7f;
    private static final float PEAK_DROP_MULTIPLIER = 1.6f;
    private static final float PEAK_DROP_DELTA_MS = 5.0f;
    private static final float SMOOTHING = 0.18f;
    private static final int SPIKE_COOLDOWN_FRAMES = 4;
    private static final int PEAK_DROP_COOLDOWN_FRAMES = 6;

    /** Deadline de subida por frame: lo que el hilo de render puede gastar copiando geometria. (o_o) */
    private static final long DEADLINE_CALM_NANOS = 3_000_000L;
    private static final long DEADLINE_DEFAULT_NANOS = 2_000_000L;
    private static final long DEADLINE_SPIKE_NANOS = 1_500_000L;
    private static final long DEADLINE_BACKLOG_NANOS = 8_000_000L;

    /** Con esta cola, el drenaje va al maximo permitido y el reloj manda. (^-^) */
    private static final int BACKLOG_TRIGGER_UPLOADS = 48;
    // [DELTA] FASE A TAMIZ (2026-12-24): el techo de 16/frame estrangulaba en atraso (el reloj de
    // 8 ms sobraba: cada subida cuesta ~0,1 ms). Medido en el humo: `[pipe] n=1408/s` con
    // `uploads=16 deadline_ms=8.0 pendientes=128`: manda el CONTEO, no el reloj, y los workers se
    // paran contra el tope de 128 resultados. Se sube el techo del regimen de atraso a 48: el
    // reloj (`uploadTimeBudgetNanos`) sigue siendo el gobernador y el conteo es solo techo. Sin
    // atraso sigue mandando el valor configurado. (o_-)
    private static final int MAX_UPLOADS_PER_FRAME = 48;

    /** Techo del presupuesto de reconstruccion (armar region cuesta ~90 us medidos en [region]). */
    private static final int MAX_REBUILD_SCHEDULES = 48;
    private static final int MIN_REBUILD_SCHEDULES = 8;
    private static final long REGION_COST_NANOS = 90_000L;
    private static final long DEADLINE_REBUILD_NANOS = 2_000_000L;
    private static final long DEADLINE_REBUILD_BACKLOG_NANOS = 4_000_000L;

    private static float smoothedFrameMs = CALM_FRAME_MS;
    private static float lastFrameMs = CALM_FRAME_MS;
    private static int spikeCooldownFrames;
    private static int calmFrames;
    private static boolean hasSamples;

    // Sondas (no cambian ninguna decision).
    private static volatile int lastRebuildBudget;
    private static volatile long lastUploadDeadlineNanos;

    private AdaptiveChunkUploadBudget() {
    }

    public static void recordFrameTimeMs(float frameTimeMs) {
        if (!Float.isFinite(frameTimeMs) || frameTimeMs <= 0.0f) {
            return;
        }

        float previousSmoothedFrameMs = smoothedFrameMs;
        boolean peakDrop = hasSamples
                && frameTimeMs >= previousSmoothedFrameMs * PEAK_DROP_MULTIPLIER
                && frameTimeMs - previousSmoothedFrameMs >= PEAK_DROP_DELTA_MS;

        lastFrameMs = frameTimeMs;
        if (frameTimeMs >= SPIKE_FRAME_MS) {
            spikeCooldownFrames = SPIKE_COOLDOWN_FRAMES;
        } else if (peakDrop) {
            spikeCooldownFrames = Math.max(spikeCooldownFrames, PEAK_DROP_COOLDOWN_FRAMES);
        }

        if (!hasSamples) {
            smoothedFrameMs = frameTimeMs;
            hasSamples = true;
            calmFrames = frameTimeMs <= CALM_FRAME_MS ? 1 : 0;
            return;
        }

        smoothedFrameMs += (frameTimeMs - smoothedFrameMs) * SMOOTHING;
        if (!peakDrop && frameTimeMs <= CALM_FRAME_MS && frameTimeMs <= previousSmoothedFrameMs + 3.0f) {
            calmFrames++;
        } else {
            calmFrames = 0;
        }
    }

    /**
     * TECHO de seguridad, no gobernador: cuantas subidas como maximo por frame. El reloj
     * ({@link #uploadTimeBudgetNanos(int)}) es el que decide de verdad, y corta el bucle a mitad.
     * Con cola se sube al techo; con el flujo al dia, el valor configurado. (o_o)
     */
    public static int chooseBudget(int configuredUploadsPerFrame) {
        return chooseBudget(configuredUploadsPerFrame, 0);
    }

    public static int chooseBudget(int configuredUploadsPerFrame, int pendingUploads) {
        int configured = TaskDispatcher.clampMaxUploadsPerFrame(configuredUploadsPerFrame);

        return pendingUploads >= BACKLOG_TRIGGER_UPLOADS ? MAX_UPLOADS_PER_FRAME : configured;
    }

    /**
     * EL GOBERNADOR: cuanto tiempo por frame puede gastar el hilo de render subiendo geometria. Con
     * atraso se sube el deadline en vez de bajarlo — estrangular el drenaje cuando hay cola es lo que
     * producia los 7,5 s medidos. (^-^)
     */
    public static long uploadTimeBudgetNanos() {
        return uploadTimeBudgetNanos(0);
    }

    public static long uploadTimeBudgetNanos(int pendingUploads) {
        long deadline;

        if (lastFrameMs >= SPIKE_FRAME_MS || smoothedFrameMs >= SPIKE_FRAME_MS || spikeCooldownFrames > 0) {
            consumeCooldownFrame();
            deadline = DEADLINE_SPIKE_NANOS;
        } else if (calmFrames >= 6 && smoothedFrameMs <= CALM_FRAME_MS && lastFrameMs <= CALM_FRAME_MS + 3.0f) {
            deadline = DEADLINE_CALM_NANOS;
        } else {
            deadline = DEADLINE_DEFAULT_NANOS;
        }

        if (pendingUploads >= BACKLOG_TRIGGER_UPLOADS) {
            deadline = Math.max(deadline, DEADLINE_BACKLOG_NANOS);
        }

        lastUploadDeadlineNanos = deadline;
        return deadline;
    }

    /**
     * Reconstrucciones a encolar este frame: tambien por deadline, con el coste medido de armar una
     * region. Es el mismo criterio que la subida, aplicado a la otra punta de la tuberia. (o_o)
     */
    public static int chooseRebuildScheduleBudget(int pendingRebuilds) {
        if (pendingRebuilds <= 0) {
            lastRebuildBudget = 0;
            return 0;
        }

        long deadline = pendingRebuilds >= BACKLOG_TRIGGER_UPLOADS
                ? DEADLINE_REBUILD_BACKLOG_NANOS
                : DEADLINE_REBUILD_NANOS;

        long fit = deadline / REGION_COST_NANOS;
        int budget = (int) Math.max(MIN_REBUILD_SCHEDULES, Math.min(MAX_REBUILD_SCHEDULES, fit));

        budget = Math.min(budget, pendingRebuilds);
        lastRebuildBudget = budget;
        return budget;
    }

    private static void consumeCooldownFrame() {
        if (spikeCooldownFrames > 0) {
            spikeCooldownFrames--;
        }
    }

    /** Sondas: el presupuesto EFECTIVO de este frame, para poder ver la realimentacion. (o_o) */
    public static int lastRebuildBudget() {
        return lastRebuildBudget;
    }

    public static long lastUploadDeadlineNanos() {
        return lastUploadDeadlineNanos;
    }

    public static float lastFrameMs() {
        return lastFrameMs;
    }

    static void reset() {
        smoothedFrameMs = CALM_FRAME_MS;
        lastFrameMs = CALM_FRAME_MS;
        spikeCooldownFrames = 0;
        calmFrames = 0;
        hasSamples = false;
    }
}