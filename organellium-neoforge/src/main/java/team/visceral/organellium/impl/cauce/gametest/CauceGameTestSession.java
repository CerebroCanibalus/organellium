package team.visceral.organellium.impl.cauce.gametest;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Debug session for manual Cauce testing in a real world.
 *
 * <p>Activated with the system property {@code organellium.cauce.gametest=true} or via
 * the {@code /cauce gametest} command. When active, every section that completes the
 * lifecycle (received → visible) is logged individually, and a summary report can be
 * produced on demand.</p>
 */
// [DELTA] — Módulo Cauce: sesión debug manual del scheduler (sin asserts).
// Permite arrancar/parar Cauce in-game y observar métricas; NO es un test real
// (los gametests de regresión están pendientes en Fase 1).
public final class CauceGameTestSession {
    private static final Logger LOGGER = LogManager.getLogger("CauceGameTest");

    private static final boolean ENABLED_BY_PROPERTY = Boolean.getBoolean("organellium.cauce.gametest");

    private static final CauceGameTestSession INSTANCE = new CauceGameTestSession();

    private volatile boolean active;
    private long sessionStartNanos;

    private final Long2ObjectMap<Snapshot> pending = new Long2ObjectOpenHashMap<>();
    private final List<Completed> completed = Collections.synchronizedList(new ArrayList<>());

    private CauceGameTestSession() {
        this.active = ENABLED_BY_PROPERTY;
    }

    public static CauceGameTestSession getInstance() {
        return INSTANCE;
    }

    public boolean isActive() {
        return this.active;
    }

    public void start() {
        this.active = true;
        this.sessionStartNanos = System.nanoTime();
        this.pending.clear();
        this.completed.clear();
        LOGGER.info("Cauce GameTest session STARTED. Move around; each completed section will be logged.");
    }

    public void stop() {
        this.active = false;
        LOGGER.info("Cauce GameTest session STOPPED. Use /cauce gametest report to see the summary.");
    }

    public void recordReceived(int chunkX, int chunkZ, int minSection, int maxSection) {
        if (!this.active) {
            return;
        }

        long now = System.nanoTime();

        synchronized (this.pending) {
            for (int y = minSection; y < maxSection; y++) {
                long key = SectionPos.asLong(chunkX, y, chunkZ);
                Snapshot snapshot = this.pending.computeIfAbsent(key, k -> new Snapshot());
                snapshot.received = now;
            }
        }
    }

    public void recordStatusReady(int chunkX, int chunkZ, int minSection, int maxSection) {
        if (!this.active) {
            return;
        }

        long now = System.nanoTime();

        synchronized (this.pending) {
            for (int y = minSection; y < maxSection; y++) {
                long key = SectionPos.asLong(chunkX, y, chunkZ);
                Snapshot snapshot = this.pending.get(key);

                if (snapshot == null) {
                    snapshot = new Snapshot();
                    this.pending.put(key, snapshot);
                }

                snapshot.statusReady = now;
            }
        }
    }

    public void recordBuilt(long sectionKey) {
        if (!this.active) {
            return;
        }

        long now = System.nanoTime();

        synchronized (this.pending) {
            Snapshot snapshot = this.pending.get(sectionKey);
            if (snapshot != null) {
                snapshot.built = now;
            }
        }
    }

    public void recordUploaded(long sectionKey) {
        if (!this.active) {
            return;
        }

        long now = System.nanoTime();

        synchronized (this.pending) {
            Snapshot snapshot = this.pending.get(sectionKey);
            if (snapshot != null) {
                snapshot.uploaded = now;
            }
        }
    }

    public void recordVisible(long sectionKey) {
        if (!this.active) {
            return;
        }

        long now = System.nanoTime();
        Snapshot snapshot;

        synchronized (this.pending) {
            snapshot = this.pending.remove(sectionKey);
        }

        if (snapshot == null) {
            return;
        }

        snapshot.visible = now;

        Completed completed = new Completed(sectionKey, snapshot);
        this.completed.add(completed);

        LOGGER.info("[CauceGameTest] section {} e2e={}ms received->ready={}ms ready->built={}ms built->uploaded={}ms uploaded->visible={}ms",
                formatSection(sectionKey),
                format(snapshot.received, snapshot.visible),
                format(snapshot.received, snapshot.statusReady),
                format(snapshot.statusReady, snapshot.built),
                format(snapshot.built, snapshot.uploaded),
                format(snapshot.uploaded, snapshot.visible));
    }

    public String buildReport() {
        var copy = new ArrayList<Completed>(this.completed);

        if (copy.isEmpty()) {
            return "Cauce GameTest: no completed sections yet.";
        }

        double[] e2e = copy.stream().mapToDouble(c -> c.e2eMs()).sorted().toArray();
        double[] receivedToReady = copy.stream().mapToDouble(c -> c.receivedToReadyMs()).filter(v -> v >= 0).sorted().toArray();
        double[] readyToBuilt = copy.stream().mapToDouble(c -> c.readyToBuiltMs()).filter(v -> v >= 0).sorted().toArray();
        double[] builtToUploaded = copy.stream().mapToDouble(c -> c.builtToUploadedMs()).filter(v -> v >= 0).sorted().toArray();
        double[] uploadedToVisible = copy.stream().mapToDouble(c -> c.uploadedToVisibleMs()).filter(v -> v >= 0).sorted().toArray();

        long elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - this.sessionStartNanos);

        return String.format(Locale.ROOT,
                "Cauce GameTest report (%d sections, %d seconds)\n" +
                        "  e2e:              %s\n" +
                        "  received->ready:  %s\n" +
                        "  ready->built:     %s\n" +
                        "  built->uploaded:  %s\n" +
                        "  uploaded->visible: %s",
                copy.size(), elapsedSeconds,
                formatStats(e2e),
                formatStats(receivedToReady),
                formatStats(readyToBuilt),
                formatStats(builtToUploaded),
                formatStats(uploadedToVisible));
    }

    private static String formatSection(long key) {
        return SectionPos.of(key).toString();
    }

    private static String format(long start, long end) {
        if (start == 0 || end == 0 || end <= start) {
            return "n/a";
        }
        return String.format(Locale.ROOT, "%.2f", (end - start) * 1.0 / 1_000_000.0);
    }

    private static String formatStats(double[] sorted) {
        if (sorted.length == 0) {
            return "n/a";
        }

        return String.format(Locale.ROOT, "p50=%.2f p95=%.2f p99=%.2f n=%d",
                percentile(sorted, 0.50),
                percentile(sorted, 0.95),
                percentile(sorted, 0.99),
                sorted.length);
    }

    private static double percentile(double[] sorted, double p) {
        if (sorted.length == 1) {
            return sorted[0];
        }

        double index = p * (sorted.length - 1);
        int lower = (int) Math.floor(index);
        int upper = (int) Math.ceil(index);

        if (lower == upper) {
            return sorted[lower];
        }

        double weight = index - lower;
        return sorted[lower] * (1.0 - weight) + sorted[upper] * weight;
    }

    private static final class Snapshot {
        long received;
        long statusReady;
        long built;
        long uploaded;
        long visible;
    }

    private record Completed(long sectionKey, Snapshot snapshot) {
        double e2eMs() {
            return latency(snapshot.received, snapshot.visible);
        }

        double receivedToReadyMs() {
            return latency(snapshot.received, snapshot.statusReady);
        }

        double readyToBuiltMs() {
            return latency(snapshot.statusReady, snapshot.built);
        }

        double builtToUploadedMs() {
            return latency(snapshot.built, snapshot.uploaded);
        }

        double uploadedToVisibleMs() {
            return latency(snapshot.uploaded, snapshot.visible);
        }

        private static double latency(long start, long end) {
            if (start == 0 || end == 0 || end <= start) {
                return -1.0;
            }
            return (end - start) * 1.0 / 1_000_000.0;
        }
    }
}
