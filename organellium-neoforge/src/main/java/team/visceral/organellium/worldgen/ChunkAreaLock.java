// [DELTA] Organellium (2026-09-21) - Module: neoforge
package team.visceral.organellium.worldgen;

import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;
import java.util.concurrent.CompletableFuture;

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

    /**
     * [DELTA] 2026-10-20 - DIAGNOSTICO DE ATASCO (watchdog).
     *
     * <p>{@code IN_ACQUIRE}: hilos que estan DENTRO de {@link #acquire} (tomando stripes o
     * PARQUEADOS en el {@code writeLock()} esperando a otro). {@code HOLDERS}: los que ya
     * tienen los stripes. La diferencia = los que estan ESPERANDO el lock.</p>
     *
     * <p>Por que importa: {@code writeLock()} es BLOQUEANTE y el pool es de 6 hilos. Con areas
     * solapadas, los 6 pueden quedar esperando => el future de la fase no completa nunca => el
     * chunk no llega => el server thread se queda bloqueado en {@code managedBlock} con TODOS
     * los ejecutores ociosos (firma medida en {@code build/_jstack_f3.txt}). Con estos dos
     * contadores el watchdog lo dice en una linea, sin jstack.</p>
     */
    public static final LongAdder IN_ACQUIRE = new LongAdder();
    public static final LongAdder HOLDERS = new LongAdder();

    /** Instantanea del area lock (para el watchdog). */
    public record Snapshot(long inAcquire, long holders, long waiting, long asyncHeld) {
    }

    public static Snapshot snapshot() {
        long in = IN_ACQUIRE.sum();
        long held = HOLDERS.sum();
        long waiting = Math.max(0L, in - held);
        return new Snapshot(in, held, waiting, ASYNC_HELD.size());
    }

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
        IN_ACQUIRE.increment();
        try {
            for (int i = 0; i < m; i++) {
                stamps[i] = LOCKS[idx[i]].writeLock();
            }
        } finally {
            IN_ACQUIRE.decrement();
        }
        HOLDERS.increment();

        held.key = key(chunkX, chunkZ, radius);
        held.stripes = idx;
        held.stamps = stamps;
        held.count = m;
        ACQUIRED.increment();
        return held.key;
    }

    /** Suelta el area tomada por {@link #acquire} o por {@link #acquireAsync}. */
    public static void release(long key) {
        if (key == Long.MIN_VALUE || key == TRY_FAILED) {
            return;
        }
        // Camino ASINCRONO: el agarre vive en el mapa (puede liberarse desde OTRO hilo que el que
        // lo tomo: `StampedLock.unlockWrite` no esta confinado al hilo, el ThreadLocal si).
        Held async = ASYNC_HELD.remove(key);
        if (async != null) {
            for (int i = async.count - 1; i >= 0; i--) {
                LOCKS[async.stripes[i]].unlockWrite(async.stamps[i]);
            }
            // Notificar DESPUES de soltar: los que esperaban reintentan y toman el area.
            notifyWaiters(async.stripes, async.count);
            return;
        }
        // Camino SINCRONO: comportamiento original (agarre por ThreadLocal).
        Held held = HELD.get();
        if (held.count == 0 || held.key != key) {
            return;
        }
        for (int i = held.count - 1; i >= 0; i--) {
            LOCKS[held.stripes[i]].unlockWrite(held.stamps[i]);
        }
        HOLDERS.decrement();
        notifyWaiters(held.stripes, held.count);
        held.count = 0;
        held.key = Long.MIN_VALUE;
    }

    /** Telemetria para el harness. */
    public static String telemetry() {
        Snapshot s = snapshot();
        return String.format(java.util.Locale.ROOT,
                "[AreaLock] acquired=%d skipped=%d stripes=%d | async=%d esperas=%d retenidas=%d "
                        + "| sync_in=%d holders=%d esperando=%d",
                ACQUIRED.sum(), SKIPPED.sum(), STRIPES, ASYNC_ACQUIRED.sum(), ASYNC_WAITED.sum(),
                ASYNC_HELD.size(), s.inAcquire(), s.holders(), s.waiting());
    }

    // =========================================================================
    // CAMINO ASINCRONO (NO BLOQUEANTE) - F1b.19
    // =========================================================================
    // POR QUE EXISTE: el camino sincrono usa `StampedLock.writeLock()` => el WORKER PARKEA. Con un
    // pool de 6 hilos, dos FEATURES con areas solapadas pueden consumir los 6 esperando y
    // deadlockear (medido: F1.6.B). El comentario del propio call site lo dice para el ORDEN
    // ("encadenando futures, no bloqueando: bloquear deadlockearia el pool") pero el AREA LOCK
    // seguia bloqueando. C2ME nunca bloquea: intenta, y si no puede se re-encola cuando el lock se
    // libera. Mismo contrato de exclusion (los MISMOS StampedLock), distinta espera.
    //
    // LANDMINE (por que NO un ThreadLocal aca): `release` puede correr en OTRO hilo que el acquire
    // (la cadena de futuros se completa donde convenga). `StampedLock.unlockWrite(stamp)` SI se
    // puede llamar desde otro hilo, pero el ThreadLocal no => el agarre vive en un mapa por clave.
    private static final java.util.concurrent.ConcurrentHashMap<Long, Held> ASYNC_HELD =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Integer, java.util.Set<Runnable>> WAITERS =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static final LongAdder ASYNC_ACQUIRED = new LongAdder();
    public static final LongAdder ASYNC_WAITED = new LongAdder();

    /** Valor de retorno de {@link #tryAcquire} cuando el area esta ocupada. */
    private static final long TRY_FAILED = 0L;

    /**
     * Claves UNICAS para el camino asincrono. LANDMINE: la clave derivada de las coords
     * (`key(x,z,radius)`) puede valer 0 y colisionar con {@link #TRY_FAILED} (con x=z=radius=0 da
     * exactamente 0). Un contador monotono elimina la ambiguedad y ademas evita que dos agarres
     * distintos del mismo chunk compartan clave en el mapa.
     */
    private static final java.util.concurrent.atomic.AtomicLong KEY_SEQ =
            new java.util.concurrent.atomic.AtomicLong(1);

    private static int[] stripeIndexes(int chunkX, int chunkZ, int radius) {
        int side = 2 * radius + 1;
        int[] idx = new int[side * side];
        int n = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                idx[n++] = stripe(chunkX + dx, chunkZ + dz);
            }
        }
        // Orden canonico + dedupe (misma garantia anti-deadlock que el camino sincrono).
        java.util.Arrays.sort(idx);
        int m = 0;
        for (int i = 0; i < n; i++) {
            if (i == 0 || idx[i] != idx[i - 1]) {
                idx[m++] = idx[i];
            }
        }
        return m == n ? idx : java.util.Arrays.copyOf(idx, m);
    }

    /**
     * Intento NO bloqueante CON el chequeo de reentrancia. SOLO es valido en el hilo que va a
     * EJECUTAR el trabajo: el ThreadLocal mide el estado de ESE hilo y de ningun otro.
     *
     * @return la clave; {@link Long#MIN_VALUE} si este hilo YA tiene un area (reentrancia: no
     *         tomar y no soltar); {@link #TRY_FAILED} si el area esta ocupada.
     */
    private static long tryAcquire(int chunkX, int chunkZ, int radius) {
        if (HELD.get().count > 0) {
            SKIPPED.increment();
            return Long.MIN_VALUE;
        }
        return tryAcquireRaw(chunkX, chunkZ, radius);
    }

    /**
     * [FIX ROBUSTEZ] Toma el area SIN mirar el ThreadLocal de reentrancia.
     *
     * <p><b>LANDMINE (por que existe esta separacion)</b>: es OBLIGATORIO para el waiter.
     * {@code waitAndRetry} corre su {@code retry} en el hilo que LIBERA el lock
     * ({@code notifyWaiters} -> {@code r.run()}), que es un hilo cualquiera: consultar {@code HELD}
     * ahi mide el estado de ESE hilo, no el de la tarea que espera. Consecuencia del bug: si el
     * hilo liberador tenia un area propia, la tarea recibia {@code Long.MIN_VALUE}, {@code
     * runHolding} dejaba {@code fromMap = null} y el trabajo de FEATURES corria DESPROTEGIDO
     * creyendo que era reentrante. (mu_μ)
     *
     * @return la clave; {@link #TRY_FAILED} si el area esta ocupada.
     */
    private static long tryAcquireRaw(int chunkX, int chunkZ, int radius) {
        int[] idx = stripeIndexes(chunkX, chunkZ, radius);
        long[] stamps = new long[idx.length];
        int got = 0;
        for (int i = 0; i < idx.length; i++) {
            long s = LOCKS[idx[i]].tryWriteLock();
            if (s == 0L) {
                for (int j = got - 1; j >= 0; j--) {
                    LOCKS[idx[j]].unlockWrite(stamps[j]);
                }
                // [FIX ROBUSTEZ] Soltamos stripes: hay que despertar a quien esperaba por ellas.
                // Sin esto el waiter queda DORMIDO con el area LIBRE (wakeup perdido) hasta que
                // OTRO release toque esas mismas stripes -- lo que puede no pasar nunca. La firma
                // del bug es un cuelgue silencioso, no un error. (￣ε￣＠)
                if (got > 0) {
                    notifyWaiters(idx, got);
                }
                return TRY_FAILED;
            }
            stamps[got++] = s;
        }
        Held h = new Held();
        h.key = KEY_SEQ.incrementAndGet();
        h.stripes = idx;
        h.stamps = stamps;
        h.count = idx.length;
        ASYNC_HELD.put(h.key, h);
        ACQUIRED.increment();
        ASYNC_ACQUIRED.increment();
        return h.key;
    }

    /**
     * Adquiere el area sin bloquear NINGUN hilo: si esta libre devuelve el futuro ya completo; si
     * no, se registra en las stripes ocupadas y REINTENTA cuando se liberen (evento, no polling).
     */
    public static CompletableFuture<Long> acquireAsync(int chunkX, int chunkZ, int radius) {
        long k = tryAcquire(chunkX, chunkZ, radius);
        if (k != TRY_FAILED) {
            return CompletableFuture.completedFuture(k);
        }
        ASYNC_WAITED.increment();
        CompletableFuture<Long> future = new CompletableFuture<>();
        waitAndRetry(chunkX, chunkZ, radius, future, 0);
        return future;
    }

    private static void waitAndRetry(int chunkX, int chunkZ, int radius,
                                     CompletableFuture<Long> future, int depth) {
        if (depth > 64) {
            // Defensa: no puede pasar (cada nivel espera un release real), pero si pasa se cae
            // rapido en vez de colgar una corrida entera.
            future.completeExceptionally(new IllegalStateException("AreaLock: reintentos agotados"));
            return;
        }
        Runnable retry = () -> {
            // [FIX ROBUSTEZ] Si otro retry ya completo el futuro, NO volver a tomar el area: el
            // agarre quedaria en ASYNC_HELD sin nadie que lo suelte = fuga permanente, y esa zona
            // no se puede volver a generar NUNCA mas. El caso OCURRE de verdad: un waiter sigue
            // registrado en las OTRAS stripes de su area despues de ganar, asi que un release
            // posterior lo vuelve a disparar. (mu_μ)
            if (future.isDone()) {
                return;
            }
            // [FIX ROBUSTEZ] tryAcquireRaw, NO tryAcquire: este runnable corre en el hilo que
            // LIBERA el lock, donde el ThreadLocal de reentrancia mide el estado equivocado.
            long k = tryAcquireRaw(chunkX, chunkZ, radius);
            if (k == TRY_FAILED) {
                waitAndRetry(chunkX, chunkZ, radius, future, depth + 1);
            } else if (!future.complete(k)) {
                // Carrera perdida contra otro retry: soltamos lo que tomamos, o queda en fuga.
                release(k);
            }
        };
        // Se registra en TODAS las stripes del area: cualquiera que se libere reintenta.
        for (int s : stripeIndexes(chunkX, chunkZ, radius)) {
            WAITERS.computeIfAbsent(s, unused -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                    .add(retry);
        }
    }

    /** Notifica a los que esperaban por estas stripes (se llama DESPUES de soltar). */
    private static void notifyWaiters(int[] stripes, int count) {
        if (WAITERS.isEmpty()) {
            return;
        }
        for (int i = 0; i < count; i++) {
            java.util.Set<Runnable> set = WAITERS.remove(stripes[i]);
            if (set == null) {
                continue;
            }
            for (Runnable r : set) {
                try {
                    r.run();
                } catch (Throwable ignored) {
                    // Un waiter roto no puede tumbar el release.
                }
            }
        }
    }

    /**
     * Corre el trabajo con el area YA tomada. Dos alcances DISTINTOS, a proposito:
     * <ul>
     *   <li>el marcador de REENTRANCIA (ThreadLocal) cubre solo la llamada SINCRONA a
     *       {@code work.get()} -- ahi es donde el `apply()` anidado del mismo chunk re-entra. No se
     *       puede dejar puesto hasta que complete el futuro: el hilo que completa puede ser otro y
     *       quedaria un marcador huerfano que haria saltear el proximo lock de ese hilo.</li>
     *   <li>el LOCK (mapa por clave) se retiene hasta que el futuro COMPLETA. Soltarlo al volver de
     *       `work.get()` seria una regresion: las escrituras de FEATURES ocurren dentro del futuro,
     *       asi que dos areas solapadas podrian interleavearse igual.</li>
     * </ul>
     */
    public static <T> CompletableFuture<T> runHolding(long acquiredKey,
                                                      java.util.function.Supplier<CompletableFuture<T>> work) {
        final Held held = HELD.get();
        final Held fromMap = (acquiredKey == Long.MIN_VALUE || acquiredKey == TRY_FAILED)
                ? null : ASYNC_HELD.get(acquiredKey);
        final CompletableFuture<T> inner;
        if (fromMap != null) {
            held.key = fromMap.key;
            held.stripes = fromMap.stripes;
            held.stamps = fromMap.stamps;
            held.count = fromMap.count;
        }
        try {
            inner = work.get();
        } catch (Throwable t) {
            // [FIX ROBUSTEZ] `work.get()` LANZO: no hay futuro al que engancharle el release, asi
            // que sin esto el agarre queda en ASYNC_HELD PARA SIEMPRE y esa zona no se puede
            // volver a tomar. Es la firma textual de FastChunkGen: "that area of the map could
            // never generate again". OJO: soltar en el `finally` NO alcanza -- el `finally` corre
            // cuando `work.get()` RETORNA, no cuando el trabajo TERMINA.
            // El llamador es un `thenCompose`, asi que una future fallida y un throw son
            // equivalentes para el; la future es mas limpia (no corta el chaining). (mu_μ)
            if (fromMap != null) {
                release(acquiredKey);
            }
            CompletableFuture<T> failed = new CompletableFuture<>();
            failed.completeExceptionally(t);
            return failed;
        } finally {
            // El marcador de reentrancia termina con la llamada sincrona.
            held.count = 0;
            held.key = Long.MIN_VALUE;
        }
        if (fromMap == null) {
            return inner;
        }
        return inner.whenComplete((result, error) -> release(acquiredKey));
    }
}
