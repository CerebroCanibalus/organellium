// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.metrics;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import team.visceral.organellium.render.bridge.cauce.CauceGameTestSession;
import team.visceral.organellium.render.bridge.cauce.scheduler.CauceLane;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

// Registra scheduled→built→rendered y expone las latencias que /organellium cauce
// status muestra al jugador.
public class ChunkLifecycleMetrics {
    private static final Logger LOGGER = LogManager.getLogger("ChunkLifecycleMetrics");
    private static final long LOG_INTERVAL_MS = 5000L;
    private static final long STALE_TIMEOUT_MS = 30000L;
    private static final double MS_PER_NS = 1.0 / 1_000_000.0;

    private static final ChunkLifecycleMetrics INSTANCE = new ChunkLifecycleMetrics();

    private final Long2ObjectMap<Snapshot> pending = Long2ObjectMaps.synchronize(new Long2ObjectOpenHashMap<>());

    private final LongArrayList receivedToReady = new LongArrayList();
    private final LongArrayList readyToScheduled = new LongArrayList();
    private final LongArrayList scheduledToBuilt = new LongArrayList();
    private final LongArrayList builtToUploaded = new LongArrayList();
    private final LongArrayList uploadedToVisible = new LongArrayList();
    private final LongArrayList endToEnd = new LongArrayList();

    // W8 ADMIT METRIC: contador de submits aceptados vs rechazados (backpressure)
    // Para diagnosticar si el cuello es admission (semáforo lleno) o worker pool (lento).
    private int submitAccepted = 0;
    private int submitRejected = 0;

    // [DELTA] 2026-10-20 - CONTADORES DE ESLABONES (diagnostico de la cadena muda).
    //
    // La cadena del cliente es: PAQUETE (received) -> EVENTO DEL TRACKER (status ready) ->
    // schedule -> build -> upload -> visible. La latencia `received->ready` solo se mide si
    // los DOS primeros eslabones disparan: si el evento del tracker nunca llega, la linea
    // [Cauce] no se loguea NUNCA y el silencio es AMBIGUO (no se sabe que eslabon falta).
    // Con estos contadores, el silencio DICE cual es.
    //
    // Hallazgo 2026-10-20: la linea [Cauce] NO aparecia en ninguna corrida reciente (0 de N
    // logs) mientras el proyecto citaba sus numeros => la metrica del cliente llevaba tiempo
    // MUERTA y las cifras venidas de ahi eran de corridas viejas.
    private final LongAdder hookReceived = new LongAdder();
    private final LongAdder hookStatusReady = new LongAdder();
    private final LongAdder hookBuildScheduled = new LongAdder();
    private final LongAdder hookBuilt = new LongAdder();
    private final LongAdder hookUploaded = new LongAdder();
    private final LongAdder hookVisible = new LongAdder();
    /** "status ready" que encontro un snapshot con `received != 0` (o sea, muestra utilizable). */
    private final LongAdder readyWithReceived = new LongAdder();

    private long lastLogTime = System.currentTimeMillis();
    /** Ventanas sin actividad consecutivas (se loguea 1 de cada IDLE_LOG_EVERY). */
    private int idleWindows;
    /** Cada cuantas ventanas sin actividad se registra el "SIN ACTIVIDAD" (12 = 1 min). */
    private static final int IDLE_LOG_EVERY = 12;

    private ChunkLifecycleMetrics() {
    }

    public static synchronized ChunkLifecycleMetrics getInstance() {
        return INSTANCE;
    }

    public synchronized void recordChunkReceived(ClientLevel world, int chunkX, int chunkZ) {
        long now = System.nanoTime();
        hookReceived.increment();

        for (int y = world.getMinSection(); y < world.getMaxSection(); y++) {
            long key = SectionPos.asLong(chunkX, y, chunkZ);
            Snapshot snapshot = pending.computeIfAbsent(key, k -> new Snapshot());
            snapshot.received = now;
        }

        CauceGameTestSession.getInstance().recordReceived(chunkX, chunkZ, world.getMinSection(), world.getMaxSection());
    }

    public synchronized void recordChunkStatusReady(ClientLevel world, int chunkX, int chunkZ) {
        long now = System.nanoTime();
        hookStatusReady.increment();

        for (int y = world.getMinSection(); y < world.getMaxSection(); y++) {
            long key = SectionPos.asLong(chunkX, y, chunkZ);
            Snapshot snapshot = pending.get(key);

            if (snapshot == null) {
                snapshot = new Snapshot();
                pending.put(key, snapshot);
            }

            // [DELTA] 2026-10-20: el PRIMER "ready" gana. La marca se llama desde DOS sitios
            // (el camino GL: el evento del tracker; y el camino agnostico: el chunk cargado en
            // el nivel) => sin este guardia la latencia se contaria DOS veces.
            long prevReady = snapshot.statusReady;
            snapshot.statusReady = now;

            if (snapshot.received != 0 && prevReady == 0L) {
                addLatency(receivedToReady, snapshot.received, now);
                readyWithReceived.increment();
            }
        }

        CauceGameTestSession.getInstance().recordStatusReady(chunkX, chunkZ, world.getMinSection(), world.getMaxSection());
    }

    public synchronized void recordBuildScheduled(long sectionKey) {
        long now = System.nanoTime();
        hookBuildScheduled.increment();
        Snapshot snapshot = pending.computeIfAbsent(sectionKey, k -> new Snapshot());

        // Avoid counting the same scheduling attempt multiple times if the section is
        // re-queued due to backpressure or promotion. Only record the first schedule
        // after the section became ready.
        if (snapshot.buildScheduled != 0) {
            return;
        }

        snapshot.buildScheduled = now;

        if (snapshot.statusReady != 0) {
            addLatency(readyToScheduled, snapshot.statusReady, now);
        }
    }

    /**
     * W8 ADMIT METRIC: registra un submit exitoso al Cauce BUILD lane.
     * Llamado desde RenderSectionManager cuando {@code cauceRouter.submitBuild} retorna true.
     */
    public synchronized void recordSubmitAccepted() {
        this.submitAccepted++;
    }

    /**
     * W8 ADMIT METRIC: registra un submit rechazado por backpressure.
     * Llamado desde RenderSectionManager cuando {@code cauceRouter.submitBuild} retorna false.
     */
    public synchronized void recordSubmitRejected() {
        this.submitRejected++;
    }

    public synchronized void recordBuilt(long sectionKey) {
        long now = System.nanoTime();
        hookBuilt.increment();
        Snapshot snapshot = pending.get(sectionKey);

        if (snapshot == null) {
            return;
        }

        snapshot.built = now;

        if (snapshot.buildScheduled != 0) {
            addLatency(scheduledToBuilt, snapshot.buildScheduled, now);
        }

        CauceGameTestSession.getInstance().recordBuilt(sectionKey);
    }

    public synchronized void recordUploaded(long sectionKey) {
        long now = System.nanoTime();
        hookUploaded.increment();
        Snapshot snapshot = pending.get(sectionKey);

        if (snapshot == null) {
            return;
        }

        snapshot.uploaded = now;

        if (snapshot.built != 0) {
            addLatency(builtToUploaded, snapshot.built, now);
        }

        CauceGameTestSession.getInstance().recordUploaded(sectionKey);
    }

    public synchronized void recordVisible(long sectionKey) {
        long now = System.nanoTime();
        hookVisible.increment();
        Snapshot snapshot = pending.remove(sectionKey);

        if (snapshot == null) {
            return;
        }

        snapshot.visible = now;

        if (snapshot.uploaded != 0) {
            addLatency(uploadedToVisible, snapshot.uploaded, now);
        }

        if (snapshot.received != 0) {
            addLatency(endToEnd, snapshot.received, now);
        }

        CauceGameTestSession.getInstance().recordVisible(sectionKey);
    }

    public synchronized void tick() {
        long now = System.currentTimeMillis();

        if (now - lastLogTime < LOG_INTERVAL_MS) {
            return;
        }

        lastLogTime = now;

        cleanupStaleSnapshots();

        // [DELTA] 2026-10-20: el silencio DEBE SER INFORMATIVO.
        //
        // Antes: si no habia muestras, NO se logueaba nada => "no hay linea [Cauce]" era
        // ambiguo (no se sabia si el instrumento estaba muerto, si la cadena no se movia, o
        // si el log se perdia). Con los contadores de eslabones, la ventana se registra
        // siempre que hubo actividad, y una vez por minuto cuando no la hubo (marcado
        // "SIN ACTIVIDAD"), que es el estado normal con el jugador quieto.
        long hooks = hookReceived.sum() + hookStatusReady.sum() + hookVisible.sum();
        boolean hayMuestras = !(endToEnd.isEmpty() && receivedToReady.isEmpty());
        if (!hayMuestras && hooks == 0) {
            idleWindows++;
            if (idleWindows % IDLE_LOG_EVERY != 0) {
                return;
            }
            LOGGER.info("[Cauce] SIN ACTIVIDAD (paquete=0 ready=0 vis=0) | " + eslabones());
            return;
        }
        idleWindows = 0;

        LOGGER.info(buildReport());
        // W2.5: telemetría VERTIGO en la misma ventana (auto-log para A/B automatizados).
        // Siempre se loguea: la distribución |dy| es el BASELINE también cuando está OFF.
        String vertigoState = team.visceral.organellium.render.bridge.cauce.scheduler.VertigoConfig.enabled()
                ? "ON" : "OFF";
        LOGGER.info("[Vertigo " + vertigoState + "] "
                + team.visceral.organellium.render.bridge.cauce.metrics.VertigoMetrics.getInstance().report());

        clearLatencies();
    }

    /** Los contadores de eslabones (para el log de "SIN ACTIVIDAD" y para diagnostico). */
    private String eslabones() {
        return String.format(Locale.ROOT,
                "ESLABONES: paquete=%d ready=%d (conReceived=%d) sched=%d built=%d up=%d vis=%d pend=%d",
                hookReceived.sum(), hookStatusReady.sum(), readyWithReceived.sum(),
                hookBuildScheduled.sum(), hookBuilt.sum(), hookUploaded.sum(), hookVisible.sum(),
                pending.size());
    }

    public synchronized Component currentReport() {
        return Component.literal(buildReport());
    }

    /**
     * Returns the most recent p95 scheduled-to-built latency in milliseconds,
     * or {@code 0.0} if no samples are available since the last reset.
     */
    public synchronized double latestScheduledToBuiltP95Ms() {
        if (scheduledToBuilt.isEmpty()) {
            return 0.0;
        }

        long[] sorted = scheduledToBuilt.toLongArray();
        LongArrays.quickSort(sorted);
        return percentile(sorted, 0.95);
    }

    private String buildReport() {
        return String.format(Locale.ROOT,
                "[Cauce] chunk lifecycle latencies (ms) over last ~5s | " +
                        "received->ready: %s | ready->scheduled: %s | scheduled->built: %s | " +
                        "built->uploaded: %s | uploaded->visible: %s | e2e: %s | " +
                        "ADMIT accepted=%d rejected=%d ratio=%.1f%% | " +
                        "ESLABONES: paquete=%d ready=%d (conReceived=%d) sched=%d built=%d up=%d vis=%d pend=%d",
                formatLatency(receivedToReady),
                formatLatency(readyToScheduled),
                formatLatency(scheduledToBuilt),
                formatLatency(builtToUploaded),
                formatLatency(uploadedToVisible),
                formatLatency(endToEnd),
                this.submitAccepted,
                this.submitRejected,
                this.submitAccepted + this.submitRejected == 0 ? 0.0
                        : 100.0 * this.submitRejected / (this.submitAccepted + this.submitRejected),
                hookReceived.sum(),
                hookStatusReady.sum(),
                readyWithReceived.sum(),
                hookBuildScheduled.sum(),
                hookBuilt.sum(),
                hookUploaded.sum(),
                hookVisible.sum(),
                pending.size()
        );
    }

    private static String formatLatency(LongArrayList values) {
        if (values.isEmpty()) {
            return "n/a";
        }

        long[] sorted = values.toLongArray();
        LongArrays.quickSort(sorted);

        return String.format(Locale.ROOT,
                "p50=%.2f p95=%.2f p99=%.2f n=%d",
                percentile(sorted, 0.50),
                percentile(sorted, 0.95),
                percentile(sorted, 0.99),
                sorted.length
        );
    }

    private static double percentile(long[] sorted, double p) {
        if (sorted.length == 1) {
            return sorted[0] * MS_PER_NS;
        }

        double index = p * (sorted.length - 1);
        int lower = (int) Math.floor(index);
        int upper = (int) Math.ceil(index);

        if (lower == upper) {
            return sorted[lower] * MS_PER_NS;
        }

        double weight = index - lower;
        return (sorted[lower] * (1.0 - weight) + sorted[upper] * weight) * MS_PER_NS;
    }

    private static void addLatency(LongArrayList target, long start, long end) {
        if (end <= start) {
            return;
        }

        target.add(end - start);
    }

    private void cleanupStaleSnapshots() {
        long staleThresholdNanos = System.nanoTime() - (STALE_TIMEOUT_MS * 1_000_000L);

        pending.values().removeIf(snapshot -> snapshot.newestTimestamp() < staleThresholdNanos);
    }

    private void clearLatencies() {
        receivedToReady.clear();
        readyToScheduled.clear();
        scheduledToBuilt.clear();
        builtToUploaded.clear();
        uploadedToVisible.clear();
        endToEnd.clear();
        // W8 ADMIT METRIC: también limpiar contadores al emitir report
        this.submitAccepted = 0;
        this.submitRejected = 0;
    }

    private static class Snapshot {
        long received;
        long statusReady;
        long buildScheduled;
        long built;
        long uploaded;
        long visible;

        long newestTimestamp() {
            long max = received;
            max = Math.max(max, statusReady);
            max = Math.max(max, buildScheduled);
            max = Math.max(max, built);
            max = Math.max(max, uploaded);
            max = Math.max(max, visible);
            return max;
        }
    }
}
