// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * W2 threading — desvío de fases worldgen síncronas a un pool propio.
 *
 * <p><b>El hallazgo que lo motiva</b> (verificado en fuentes 1.21.1): las fases
 * SURFACE/CARVERS/FEATURES corren en UN SOLO hilo dedicado {@code "worldgen"}
 * (ProcessorMailbox de ChunkMap) en SERIE para todos los chunks, mientras el
 * server thread espera (~50% en waitForTasks). El patrón C2ME es paralelizar
 * ENTRE chunks: desviar la ejecución de una fase a workers propios libera el
 * hilo worldgen para procesar el siguiente chunk → paralelismo real.</p>
 *
 * <p><b>Seguridad</b>: el patrón es el mismo que vanilla ya usa para NOISE/BIOMES
 * (supplyAsync al backgroundExecutor) — el futuro incompleto hace que
 * {@code runUntilWait()} retorne y {@code runGenerationTask} reprograme la
 * continuación cuando completa. Cada chunk escribe solo en sí mismo; las
 * dependencias de capa garantizan padres estables antes de empezar. FEATURES
 * queda EXCLUIDO siempre (C2ME lo documenta inseguro: mods escriben a vecinos).</p>
 *
 * <p><b>Config</b>: {@code -Dorganellium.threading.phases=surface,carvers}
 * (DEFAULT OFF desde 2026-08-27). Default OFF porque el A/B final mostró que
 * el threading AUMENTA el tiempo por chunk individual en +36.7% (SURFACE +39.8%,
 * CARVERS +53.8%, FEATURES +28.9%) por contención del pool, aunque sí aumenta
 * el throughput agregado (más chunks procesados en paralelo). El trade-off
 * favorece singleplayer (donde cada chunk individual importa) sobre multiplayer
 * (donde el throughput agregado importa más).
 *
 * <p>Para habilitar (recomendado solo en servidores multiplayer con muchos
 * jugadores explorando): {@code -Dorganellium.threading.phases=surface,carvers}.
 * Para desactivar explícitamente: {@code off} o cadena vacía.</p>
 */
public final class WorldgenPhaseOffloader {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Threading");

    private static final WorldgenPhaseOffloader INSTANCE = new WorldgenPhaseOffloader();

    /**
     * Fases desviadas por defecto (decisión General 2026-08-27: default OFF).
     * Razón: A/B final mostró +36.7% tiempo por chunk individual con threading ON,
     * debido a contención del pool. Threading sigue siendo útil para throughput
     * agregado (multijugador) pero empeora la experiencia singleplayer.
     * Para activar: -Dorganellium.threading.phases=surface,carvers
     */
    private static final String DEFAULT_PHASES = "off";

    private final Set<String> phases;
    private volatile Set<String> runtimePhasesOverride = null;
    /**
     * [DELTA] 2026-10-20: tipo concreto para poder leer el estado del pool (activos/cola).
     * `Executors.newFixedThreadPool` devuelve un `ThreadPoolExecutor`; con el tipo declarado
     * `ExecutorService` no se podria preguntar "¿hay workers vivos?" que es justo la pregunta
     * del watchdog cuando el server thread queda bloqueado.
     */
    private final java.util.concurrent.ThreadPoolExecutor pool;
    private final ThreadLocal<Boolean> onPoolWorker;
    private final AtomicLong offloadedCount = new AtomicLong();
    private final AtomicLong offloadedNanos = new AtomicLong();

    private WorldgenPhaseOffloader() {
        String raw = System.getProperty("organellium.threading.phases", DEFAULT_PHASES).trim().toLowerCase(Locale.ROOT);
        boolean disabled = raw.isEmpty() || raw.equals("off");
        // FEATURES NUNCA (inseguro — C2ME: mods escriben a vecinos durante features).
        // NOTA BUG FIX (2026-08-22): antes se hacía Set.of(...).remove("features") —
        // Set.of es INMUTABLE → UnsupportedOperationException → ExceptionInInitializerError
        // → la clase quedaba en estado erróneo PERMANENTE y TODO ChunkStep.apply moría
        // con NoClassDefFoundError → generación clavada al 0%.
        Set<String> parsed;
        if (disabled) {
            parsed = Set.of();
        } else {
            parsed = java.util.Arrays.stream(raw.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .filter(s -> !s.equals("features"))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
        this.phases = parsed;

        int cores = Runtime.getRuntime().availableProcessors();
        // [DELTA] (2026-10-26) EL DEFAULT ES 2, NO `cores-2`. MEDIDO (pregen radio 8, 6 nucleos,
        // 2 reps): `pool=2` da 48,70 ch/s y `pool=4` da 48,95 => **NEUTRAL**. Pero `pool=4` hace
        // **+42 % de PhaseWork** (11,25 vs 6,55 s) y **el doble de NOISE** (39,4 vs 17,1 ms): los
        // 2 hilos de mas no compran tasa, solo meten mas celdas compitiendo por el DEVICE.
        //
        // POR QUE el 21 % de ocupacion de 2026-10-18 no lo desmiente: ese numero decia que el pool
        // NO era el cuello, no que hubiera que darle 4 hilos. Con el coral el fill lo hace la GPU y
        // el `parallelism` del pipeline es 1,0-1,9 => 2 hilos ya cubren lo que hay.
        //
        // El override sigue mandando (`-Dorganellium.threading.pool=N`, 1..32).
        int threads = 2;
        String poolProp = System.getProperty("organellium.threading.pool");
        if (poolProp != null && !poolProp.isBlank()) {
            try {
                threads = Math.max(1, Math.min(32, Integer.parseInt(poolProp.trim())));
            } catch (NumberFormatException e) {
                LOGGER.warn("[Threading] organellium.threading.pool='{}' invalido; uso {}", poolProp, threads);
            }
        }
        AtomicInteger idx = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "organellium-worldgen-" + idx.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        // [DELTA] I0 (2026-10-21): UN SOLO DUENO DEL FILL. Con el flag
        // `organellium.corazon.poolUnico` el offloader y el fill comparten UNA instancia con el
        // tope acordado; sin el flag se queda el pool de siempre (comportamiento viejo).
        ExecutorService propio = Executors.newFixedThreadPool(threads, factory);
        ExecutorService elegido = null;
        try {
            elegido = team.visceral.organellium.worldgen.corazon.OrganelliumPoolUnico
                    .ejecutorDelOffloader(propio);
        } catch (Throwable t) {
            elegido = propio;
        }
        this.pool = (java.util.concurrent.ThreadPoolExecutor) elegido;
        this.onPoolWorker = ThreadLocal.withInitial(() -> Boolean.FALSE);

        if (!this.phases.isEmpty()) {
            LOGGER.info("[Threading] Offload ACTIVO para fases {} (pool={} hilos, cores={}). Kill switch: -Dorganellium.threading.phases=off",
                    this.phases, threads, cores);
        } else {
            LOGGER.info("[Threading] Offload DESACTIVADO (-Dorganellium.threading.phases=off)");
        }
    }

    public static WorldgenPhaseOffloader getInstance() {
        return INSTANCE;
    }

    /** ¿La fase debe desviarse al pool? */
    public boolean enabledFor(String phase) {
        Set<String> runtimeOverride = this.runtimePhasesOverride;
        if (runtimeOverride != null) {
            return runtimeOverride.contains(phase);
        }
        return phases.contains(phase);
    }

    /**
     * FASE 2.7 — runtime override for which phases to offload (used by gametests
     * to switch on threading without restarting the JVM). When set to a non-null
     * set, this REPLACES the config-driven phases. Pass an empty set to disable
     * offloading entirely (useful for A/B comparison).
     */
    public void setPhasesForTesting(Set<String> runtimePhases) {
        this.runtimePhasesOverride = runtimePhases;
    }

    /** Pool de workers para uso externo (BatchingNoiseScheduler). */
    public ExecutorService getPool() {
        return pool;
    }

    // =====================================================================
    // [DELTA] 2026-10-20 - DIAGNOSTICO DE ATASCO (watchdog)
    // =====================================================================
    // La pregunta que responde: "¿hay alguien trabajando?" Si `activos == 0` y la cola esta
    // vacia, NADIE esta haciendo el trabajo del chunk que el server thread espera => el
    // future de la fase no va a completar nunca (firma del cuelgue de setInitialSpawn:
    // build/_jstack_f3.txt, con TODOS los ejecutores ociosos y el commonPool a 0,00 ms).
    public int poolActive() {
        return pool.getActiveCount();
    }

    public int poolSize() {
        return pool.getPoolSize();
    }

    public int poolQueued() {
        return pool.getQueue().size();
    }

    public String poolSummary() {
        return String.format(java.util.Locale.ROOT, "activos=%d cola=%d hilos=%d completados=%d",
                poolActive(), poolQueued(), poolSize(), pool.getCompletedTaskCount());
    }

    /**
     * ¿El hilo actual es worker nuestro? Guard anti-recursión: cuando el trabajo
     * desviado re-invoca {@code ChunkStep.apply} desde el pool, el mixin debe
     * dejarlo pasar al cuerpo original sin interceptar de nuevo.
     */
    public boolean isOnPoolWorker() {
        return onPoolWorker.get();
    }

    /**
     * Fijar el flag de pool worker. Usado por WorldgenBatcher para marcar
     * workers que procesan batches (evita re-intercept del mixin).
     */
    public void setOnPoolWorker(boolean value) {
        onPoolWorker.set(value);
    }

    /**
     * Desvía el trabajo al pool. El supplier DEBE ser la re-invocación del
     * cuerpo original (el guard anti-recursión ya está puesto por el caller).
     */
    public <T> CompletableFuture<T> offload(String phase, java.util.function.Supplier<java.util.concurrent.CompletableFuture<T>> work) {
        offloadedCount.incrementAndGet();
        long start = System.nanoTime();
        return CompletableFuture.supplyAsync(() -> {
                    onPoolWorker.set(true);
                    try {
                        return work.get();
                    } finally {
                        onPoolWorker.set(false);
                        offloadedNanos.addAndGet(System.nanoTime() - start);
                    }
                }, pool)
                .thenCompose(f -> f); // aplana el future interno (apply devuelve future)
    }

    /** Telemetría para el harness: desvíos y tiempo acumulado en workers. */
    public String telemetry() {
        long count = offloadedCount.get();
        double secs = offloadedNanos.get() / 1e9;
        return String.format(Locale.ROOT, "[Threading] fases=%s offloads=%d workerTime=%.1fs",
                phases.isEmpty() ? "OFF" : phases, count, secs);
    }
}
