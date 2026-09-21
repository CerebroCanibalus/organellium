// [DELTA] Organellium (2026-09-21) - Module: neoforge
package team.visceral.organellium.impl.server;

import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;

/**
 * [DELTA] Area lock por chunk - safety para fases que escriben a VECINOS.
 *
 * <p><b>Por que existe</b>: el set paralelizable del offload excluia FEATURES porque
 * "mods escriben a vecinos durante la colocacion de features". Pero vanilla DECLARA ese
 * alcance: {@code ChunkPyramid} registra FEATURES con {@code blockStateWriteRadius(1)}, y
 * {@code WorldGenRegion.ensureCanWrite} DESCARTA toda escritura fuera de ese radio
 * (verificado en fuentes 1.21.1, linea 250). O sea: el alcance de escritura esta acotado a
 * la vecindad 3x3 -> un lock de area por posicion de chunk lo hace seguro.</p>
 *
 * <p><b>Que garantiza</b>: dos FEATURES concurrentes cuyas areas se solapan NO se
 * interleavan. Las que estan a >= 2 chunks de distancia corren libres.</p>
 *
 * <p><b>Que NO garantiza</b>: el ORDEN entre dos escrituras al mismo bloque desde chunks
 * vecinos. Eso queda a merced del scheduler (vanilla es single-thread, asi que el suyo es
 * determinista). Es el techo conocido de esta version: ver
 * {@code docs/perf/ab-ledger.md} -> "PARALELISMO".</p>
 *
 * <p><b>Deadlock</b>: los stripes se adquieren SIEMPRE en orden ASCENDENTE de indice
 * (orden canonico global) y deduplicados -> no hay ciclo posible. StampedLock.writeLock()
 * NO es reentrante, y el dedupe cubre las colisiones dentro de UNA adquisicion. La
 * reentrancia del MISMO thread (mismo chunk) se saltea con el guard de {@link #acquire}.</p>
 *
 * <p><b>Memoria</b>: stripes fijos (no hay mapa por chunk, no hay leak ni cleanup). El
 * sobre-lockeo por colision es seguro por construccion; con 8192 stripes y 6 workers la
 * colision esperada es < 1.</p>
 */
public final class ChunkAreaLock {

    private static final int STRIPES = 8192;
    private static final int STRIPE_MASK = STRIPES - 1;
    private static final StampedLock[] LOCKS = new StampedLock[STRIPES];

    /** Cuantas areas se tomaron (telemetria). */
    public static final LongAdder ACQUIRED = new LongAdder();
    /** Cuantas adquisiciones se saltearon por reentrancia/bloqueo previo. */
    public static final LongAdder SKIPPED = new LongAdder();

    static {
        for (int i = 0; i < STRIPES; i++) {
            LOCKS[i] = new StampedLock();
        }
    }

    private static final ThreadLocal<Held> HELD = ThreadLocal.withInitial(Held::new);

    private ChunkAreaLock() {
    }

    private static final class Held {
        long key = Long.MIN_VALUE;
        int[] stripes = new int[0];
        long[] stamps = new long[0];
        int count = 0;
    }

    private static int stripe(int chunkX, int chunkZ) {
        // Mezcla barata; el patron exacto no importa porque el lockeo de mas es seguro.
        int h = chunkX * 0x9E3779B1 ^ chunkZ * 0x85EBCA77;
        h ^= (h >>> 16);
        return h & STRIPE_MASK;
    }

    private static long key(int chunkX, int chunkZ, int radius) {
        return ((long) chunkX << 40) ^ ((long) chunkZ << 8) ^ radius;
    }

    /**
     * Toma el area (2r+1)^2 centrada en (chunkX, chunkZ).
     *
     * @return la clave a pasar a {@link #release}; o {@link Long#MIN_VALUE} si el thread YA
     *         tenia un area tomada (reentrancia defensiva: no re-tomar, no soltar).
     */
    public static long acquire(int chunkX, int chunkZ, int radius) {
        Held held = HELD.get();
        if (held.count > 0) {
            // Ya tenemos un area en este thread (el caso normal es el apply() anidado del
            // mismo chunk). Re-tomar seria auto-deadlock con StampedLock no reentrante.
            SKIPPED.increment();
            return Long.MIN_VALUE;
        }

        int side = 2 * radius + 1;
        int[] idx = new int[side * side];
        int n = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                idx[n++] = stripe(chunkX + dx, chunkZ + dz);
            }
        }

        // Orden canonico + dedupe: sin esto dos workers con areas solapadas tomadas en
        // ordenes opuestos se deadlockean, y una colision dentro de la misma area se
        // auto-deadlockea.
        java.util.Arrays.sort(idx);
        int m = 0;
        for (int i = 0; i < n; i++) {
            if (i == 0 || idx[i] != idx[i - 1]) {
                idx[m++] = idx[i];
            }
        }

        long[] stamps = new long[m];
        for (int i = 0; i < m; i++) {
            stamps[i] = LOCKS[idx[i]].writeLock();
        }

        held.key = key(chunkX, chunkZ, radius);
        held.stripes = idx;
        held.stamps = stamps;
        held.count = m;
        ACQUIRED.increment();
        return held.key;
    }

    /** Suelta el area tomada por {@link #acquire}. Ignora claves ajenas o ya soltadas. */
    public static void release(long key) {
        Held held = HELD.get();
        if (held.count == 0 || held.key != key) {
            return;
        }
        for (int i = held.count - 1; i >= 0; i--) {
            LOCKS[held.stripes[i]].unlockWrite(held.stamps[i]);
        }
        held.count = 0;
        held.key = Long.MIN_VALUE;
    }

    /** Telemetria para el harness. */
    public static String telemetry() {
        return String.format(java.util.Locale.ROOT,
                "[AreaLock] acquired=%d skipped=%d stripes=%d", ACQUIRED.sum(), SKIPPED.sum(), STRIPES);
    }
}
