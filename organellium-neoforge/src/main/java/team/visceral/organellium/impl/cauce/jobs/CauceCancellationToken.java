package team.visceral.organellium.impl.cauce.jobs;

import team.visceral.organellium.impl.util.task.CancellationToken;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thread-safe cancellation token used by the Cauce chunk build pipeline.
 *
 * <p>Each token is shared between a {@link team.visceral.organellium.impl.render.chunk.RenderSection}
 * and the async build task submitted to the {@code BUILD} lane. When the section is invalidated,
 * destroyed, or superseded by a newer update, the token is cancelled so the worker can stop early.</p>
 */
// [DELTA] — Módulo Cauce: token de cancelación cooperativo para jobs de chunk.
// Permite al scheduler invalidar tareas obsoletas (chunk ya re-solicitado o
// fuera de rango) para que el worker las descarte sin consumir tiempo de CPU.
public final class CauceCancellationToken implements CancellationToken {
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    @Override
    public boolean isCancelled() {
        return this.cancelled.get();
    }

    @Override
    public void setCancelled() {
        this.cancelled.set(true);
    }
}
