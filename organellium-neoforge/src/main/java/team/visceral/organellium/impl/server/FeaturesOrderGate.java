// [DELTA] Organellium (2026-09-21) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] Orden CANONICO para FEATURES paralelo.
 *
 * <p><b>El problema</b>: FEATURES escribe a sus vecinos (blockStateWriteRadius 1). El
 * {@link ChunkAreaLock} evita que dos FEATURES se INTERLEAVEN, pero NO fija el ORDEN: si dos
 * chunks vecinos escriben el MISMO bloque, el valor final depende de quien corra ultimo.
 * Vanilla las corre en un solo hilo, asi que su orden es determinista. Sin esto, el terreno
 * varia entre corridas del mismo seed.</p>
 *
 * <p><b>La solucion</b>: orden total canonico por (z, x). El FEATURES de C espera a los 4
 * vecinos de N(C) con clave MENOR - siempre los mismos offsets, asi que la relacion es un
 * DAG con un frente diagonal (paralelismo de sobra: el ancho del area).</p>
 *
 * <p><b>No bloquea hilos</b>: encadena futures ({@code allOf(...).thenCompose(work)}). Si
 * bloqueara, 6 workers esperando predecesores encolados = deadlock del pool.</p>
 *
 * <p><b>Sin stall</b>: se saltea el predecesor si (a) el status FEATURES le esta vedado
 * ({@code isStatusDisallowed}, via AT) -> nunca va a correr, no hay orden que imponer, y
 * vanilla tampoco lo ordena; o (b) ya lo completo ({@code getPersistedStatus} >= FEATURES).
 * El caso (b) es la clave del ciclo de vida: {@link #complete} corre DESPUES de que vanilla
 * setee el persisted status (el offload re-entra {@code apply()}, asi que el futuro externo
 * completa despues de {@code completeChunkGeneration}), por lo que un sucesor que llegue
 * despues ve el status ya actualizado y NO busca la entrada removida.</p>
 *
 * <p><b>Ciclo de vida</b>: el registro solo contiene FEATURES <b>en vuelo</b>, y
 * {@link #complete} lo vacia. No hay leak ni cleanup periodico.</p>
 *
 * <p><b>Caveat honesto</b>: el chequeo de {@code isStatusDisallowed} es una FOTO. Si el
 * ticket del vecino sube entre la foto y la corrida, podria ejecutar FEATURES en paralelo.
 * Ahi el que salva de la corrupcion es el {@link ChunkAreaLock}; el orden en ese caso raro
 * queda a merced del scheduler.</p>
 */
public final class FeaturesOrderGate {

    /** Orden (z, x): predecesores de C = los 4 vecinos de clave menor. Offsets fijos. */
    private static final int[][] PREDECESSORS = {{-1, -1}, {0, -1}, {1, -1}, {-1, 0}};

    /** FEATURES en vuelo por chunk. Se crea al esperar y se vacia en {@link #complete}. */
    private static final ConcurrentHashMap<Long, CompletableFuture<Void>> IN_FLIGHT =
            new ConcurrentHashMap<>();

    public static final LongAdder GATED = new LongAdder();
    public static final LongAdder SKIPPED_DONE = new LongAdder();
    public static final LongAdder SKIPPED_DISALLOWED = new LongAdder();

    private FeaturesOrderGate() {
    }

    @FunctionalInterface
    public interface HolderLookup {
        GenerationChunkHolder get(int chunkX, int chunkZ);
    }

    private static long key(int x, int z) {
        return ((long) z << 32) | (x & 0xFFFFFFFFL);
    }

    /**
     * Futuro que completa cuando los predecesores de (cx, cz) terminaron su FEATURES.
     * Nunca bloquea: el llamador debe encadenar con {@code thenCompose}.
     */
    public static CompletableFuture<Void> gate(int cx, int cz, HolderLookup lookup) {
        List<CompletableFuture<Void>> deps = null;
        for (int[] d : PREDECESSORS) {
            int px = cx + d[0];
            int pz = cz + d[1];
            GenerationChunkHolder holder = lookup.get(px, pz);
            if (holder == null) {
                continue;
            }
            if (holder.isStatusDisallowed(ChunkStatus.FEATURES)) {
                SKIPPED_DISALLOWED.increment();
                continue;
            }
            ChunkStatus status = holder.getPersistedStatus();
            if (status != null && !status.isBefore(ChunkStatus.FEATURES)) {
                SKIPPED_DONE.increment();
                continue;
            }
            if (deps == null) {
                deps = new ArrayList<>(4);
            }
            deps.add(IN_FLIGHT.computeIfAbsent(key(px, pz), k -> new CompletableFuture<>()));
        }
        if (deps == null) {
            return CompletableFuture.completedFuture(null);
        }
        GATED.increment();
        return CompletableFuture.allOf(deps.toArray(new CompletableFuture[0]));
    }

    /**
     * Marca el FEATURES de (cx, cz) como terminado y despierta a sus sucesores.
     * Llamar SIEMPRE, incluso si el trabajo fallo (si no, los sucesores esperarian para
     * siempre).
     */
    public static void complete(int cx, int cz) {
        CompletableFuture<Void> future = IN_FLIGHT.remove(key(cx, cz));
        if (future != null) {
            future.complete(null);
        }
    }

    /** Telemetria para el harness. */
    public static String telemetry() {
        return String.format(java.util.Locale.ROOT,
                "[FeaturesOrderGate] enVuelo=%d gateadas=%d skipDone=%d skipDisallowed=%d",
                IN_FLIGHT.size(), GATED.sum(), SKIPPED_DONE.sum(), SKIPPED_DISALLOWED.sum());
    }
}
