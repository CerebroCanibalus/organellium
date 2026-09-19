// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 2d
//
// ADR 0006 paso 2d — Prioridad por `currentSyncLoad` (patron C2ME).
//
// C2ME mantiene el `worldgenMailbox` vanilla intacto y solo cambia la
// PRIORIDAD de las tasks en cola cuando hay un `currentSyncLoad`. El boost
// se aplica via el `ChunkTaskPriorityQueueSorter` que vanilla ya tiene:
// - `ChunkHolder.getQueueLevel()` retorna el nivel actual.
// - `ChunkTaskPriorityQueue` ordena tasks por nivel (menor = primero).
// - Nuestro mixin override `getQueueLevel()` para devolver
//   `min(realQueueLevel, distanceToSyncLoad if <=8)` cuando hay sync load.
//
// Sin pool. Sin sobrescribir `runGenerationTasks`. Vanilla corre el mailbox
// single-threaded tal cual. Sin deadlock (no hay races).
//
// Gated: motor.enabled AND cyt.ownScheduling. OFF -> vanilla EXACTO.

package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.world.level.ChunkPos;

/**
 * ADR 0006 paso 2d — solo mantiene el `currentSyncLoad`. El boost de prioridad
 * se aplica via `MixinChunkHolderQueueLevel` que override `getQueueLevel()`.
 */
public final class OrganelliumSchedulingOwner {

    private static final OrganelliumSchedulingOwner INSTANCE = new OrganelliumSchedulingOwner();

    /**
     * Chunk que el server thread esta esperando sincronicamente. Sus vecinos
     * (radio 1, 3x3 = 8 vecinos) reciben boost de prioridad via
     * `MixinChunkHolderQueueLevel`.
     */
    private volatile ChunkPos currentSyncLoad = null;

    private OrganelliumSchedulingOwner() {}

    public static OrganelliumSchedulingOwner getInstance() {
        return INSTANCE;
    }

    /** Marca el chunk que el server thread espera sincronicamente (server thread). */
    public void setCurrentSyncLoad(int x, int z) {
        this.currentSyncLoad = new ChunkPos(x, z);
    }

    /** Limpia el sync-load (server thread). */
    public void clearCurrentSyncLoad() {
        this.currentSyncLoad = null;
    }

    /** Devuelve el currentSyncLoad (volatile, lectura thread-safe). */
    public ChunkPos getCurrentSyncLoad() {
        return this.currentSyncLoad;
    }
}
