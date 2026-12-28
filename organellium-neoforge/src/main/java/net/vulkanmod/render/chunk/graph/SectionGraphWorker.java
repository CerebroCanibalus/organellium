// [DELTA] CULLING 2.0 (2026-12-20) - F2: worker del grafo con doble generacion.
package net.vulkanmod.render.chunk.graph;

/**
 * [DELTA] CULLING 2.0 (2026-12-20) - Hilo del grafo.
 *
 * <p>Un solo hilo daemon procesa el ultimo {@link SectionGraphSolver.Snapshot} pedido. Si llegan
 * pedidos mientras trabaja, se COALESCEN en el mas nuevo (lo viejo ya no importa). El render
 * thread nunca espera: llama {@link #submit} y {@link #poll()} en frames posteriores. Un
 * resultado de generacion vieja se descarta. (o_O)</p>
 */
public final class SectionGraphWorker {

    private final Object lock = new Object();
    private SectionGraphSolver.Snapshot pending;
    private SectionGraphSolver.Result latest;
    private int lastAppliedGeneration = -1;
    private int lastSubmittedGeneration = -1;
    private boolean running;
    private boolean stopped;
    private Thread thread;

    public SectionGraphWorker() {
        this("Organellium-CullGraph");
    }

    public SectionGraphWorker(String name) {
        this.thread = new Thread(this::loop, name);
        this.thread.setDaemon(true);
        this.thread.start();
    }

    /** Encola un snapshot. Si ya hay uno esperando, lo sustituye (ultimo gana). (o_-) */
    public void submit(SectionGraphSolver.Snapshot snapshot) {
        synchronized (this.lock) {
            if (this.stopped) {
                snapshot.inUse = false;
                return;
            }
            if (this.pending == null || snapshot.generation >= this.pending.generation) {
                if (this.pending != null) {
                    this.pending.inUse = false; // reemplazado sin resolver: su buffer queda libre (o_-)
                }
                this.pending = snapshot;
                this.lastSubmittedGeneration = snapshot.generation;
            } else {
                snapshot.inUse = false;
            }
            this.lock.notifyAll();
        }
    }

    /** Toma el ultimo resultado disponible (o null). Descarta generaciones ya vistas. (o_-) */
    public SectionGraphSolver.Result poll() {
        synchronized (this.lock) {
            SectionGraphSolver.Result result = this.latest;
            this.latest = null;
            if (result == null) {
                return null;
            }
            if (result.generation <= this.lastAppliedGeneration) {
                return null; // viejo: se descarta. (o_-)
            }
            this.lastAppliedGeneration = result.generation;
            return result;
        }
    }

    public int lastSubmittedGeneration() {
        synchronized (this.lock) {
            return this.lastSubmittedGeneration;
        }
    }

    public boolean idle() {
        synchronized (this.lock) {
            return !this.running && this.pending == null;
        }
    }

    public void stop() {
        synchronized (this.lock) {
            this.stopped = true;
            if (this.pending != null) {
                this.pending.inUse = false;
                this.pending = null;
            }
            this.lock.notifyAll();
        }
    }

    private void loop() {
        while (true) {
            SectionGraphSolver.Snapshot snapshot;
            synchronized (this.lock) {
                while (!this.stopped && this.pending == null) {
                    try {
                        this.lock.wait(50L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (this.stopped) {
                    return;
                }
                snapshot = this.pending;
                this.pending = null;
                this.running = true;
            }

            SectionGraphSolver.Result result;
            try {
                result = SectionGraphSolver.solve(snapshot);
            } catch (Throwable t) {
                result = null;
            } finally {
                snapshot.inUse = false; // el solver ya no lee los arrays: el pool puede reutilizarlos (o_-)
            }

            synchronized (this.lock) {
                this.running = false;
                if (result != null && result.generation > this.lastAppliedGeneration
                        && (this.latest == null || result.generation > this.latest.generation)) {
                    this.latest = result;
                }
                this.lock.notifyAll();
            }
        }
    }
}
