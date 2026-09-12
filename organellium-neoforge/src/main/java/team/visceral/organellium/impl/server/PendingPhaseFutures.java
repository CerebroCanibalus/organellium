// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.9.B
//
// FASE 2.9.B — PendingPhaseFutures.
//
// Cuando el `ChunkStepOffloadMixin` intercepta `ChunkStep.apply()` en el
// path scheduler-driven, NO ejecuta la fase: registra la fase en el
// `ChunkScheduler`, crea un `CompletableFuture<ChunkAccess>` y lo guarda aqui.
// El `OrganelliumChunkTaskDriver` ejecuta la fase via
// `OrganelliumPhaseExecutor`, luego retira el future de aqui y lo completa.
//
// Key: (ChunkPos.longKey, phaseName). Value: el future que vanilla espera.
//
// Thread-safety: ConcurrentHashMap. complete() + remove() en el worker; el
// server thread solo hace put() al interceptar apply().

package team.visceral.organellium.impl.server;

import net.minecraft.world.level.chunk.ChunkAccess;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FASE 2.9.B — futures pendientes por (chunk, phase), completados por el driver.
 */
public final class PendingPhaseFutures {

    private static final PendingPhaseFutures INSTANCE = new PendingPhaseFutures();

    private record Key(long chunkKey, String phase) {
    }

    /** Un pending reclamado por el driver para despacho. */
    public record Pending(int chunkX, int chunkZ, String phase, CompletableFuture<ChunkAccess> future) {
    }

    private final Map<Key, CompletableFuture<ChunkAccess>> pending = new ConcurrentHashMap<>();

    private PendingPhaseFutures() {
    }

    public static PendingPhaseFutures getInstance() {
        return INSTANCE;
    }

    private static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    /**
     * Registra un future pendiente para (chunk, phase). Crea uno nuevo si no
     * existe; retorna el existente para que vanilla espere el mismo future.
     */
    public CompletableFuture<ChunkAccess> register(int chunkX, int chunkZ, String phase) {
        Key key = new Key(chunkKey(chunkX, chunkZ), phase);
        return pending.computeIfAbsent(key, k -> new CompletableFuture<>());
    }

    /**
     * FASE 2.9.B — reclama (y remueve) todos los pending actuales para que el
     * driver los despache. Cada pending lleva su own future; el worker lo
     * completa directamente. Weakly-consistent iteration de ConcurrentHashMap:
     * seguro aunque el mixin registre nuevos durante el claim.
     */
    public List<Pending> claimAll() {
        List<Pending> claimed = new ArrayList<>();
        for (Map.Entry<Key, CompletableFuture<ChunkAccess>> entry : pending.entrySet()) {
            Key key = entry.getKey();
            CompletableFuture<ChunkAccess> future = entry.getValue();
            if (pending.remove(key, future)) {
                claimed.add(new Pending((int) (key.chunkKey() >> 32), (int) key.chunkKey(),
                        key.phase(), future));
            }
        }
        return claimed;
    }

    /**
     * Completa y remueve el future de (chunk, phase). No-op si no existe
     * (el driver puede completar una fase que vanilla ya resolvio).
     * Completa exceptional si {@code error} != null.
     */
    public void complete(int chunkX, int chunkZ, String phase, ChunkAccess result, Throwable error) {
        Key key = new Key(chunkKey(chunkX, chunkZ), phase);
        CompletableFuture<ChunkAccess> future = pending.remove(key);
        if (future == null) {
            return;
        }
        if (error != null) {
            future.completeExceptionally(error);
        } else {
            future.complete(result);
        }
    }

    /** Numero de futures en flight. */
    public int size() {
        return pending.size();
    }

    /** Limpia todo (world unload / bridge disable). */
    public void clear() {
        pending.clear();
    }

    public String report() {
        return "pending_futures=" + pending.size();
    }
}
