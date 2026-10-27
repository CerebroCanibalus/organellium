// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Timeline de estrés CPU/GPU (W2.5, decisión del General 2026-08-22):
 * muestrea cada segundo el uso de CPU del proceso y por grupo de hilos,
 * más la utilización de GPU vía nvidia-smi (Windows/NVIDIA), y escribe un
 * CSV streaming a {@code build/cpu-gpu-timeline.csv} — así sabemos CUÁNDO se
 * estresan, POR QUÉ (correlación con las fases del harness) y CUÁNTO.
 *
 * <p>Activación: {@code -Dorganellium.profile.timeline=true} (idempotente,
 * no-op sin el flag). El CSV se escribe línea a línea: sobrevive a crashes.</p>
 *
 * <p>Grupos de hilos trazados (prefijos): Server thread, worldgen (mailbox
 * vanilla), Render thread, Worker-Main (noise/biomes ForkJoinPool) y
 * organellium-worldgen-N (nuestro pool W2).</p>
 */
public final class CpuGpuTimelineProfiler {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Timeline");
    private static final CpuGpuTimelineProfiler INSTANCE = new CpuGpuTimelineProfiler();

    private static final long INTERVAL_MS = 1000;

    /** CSV de salida; el default absoluto lo inyecta build.gradle.kts (buildDir del repo). */
    private static final Path CSV_PATH = Path.of(
            System.getProperty("organellium.profile.timeline.out", "build/cpu-gpu-timeline.csv"));

    /** Grupos de hilos: prefijo de nombre → columna CSV. */
    private static final String[][] THREAD_GROUPS = {
            {"Server thread", "ms_server"},
            {"worldgen", "ms_worldgen"},
            {"Render thread", "ms_render"},
            {"Worker-Main", "ms_workers"},
            {"organellium-worldgen", "ms_workers"},
            // [DELTA] (2026-10-21) El drain del LayerScheduler ("organellium-sched") es el
            // hilo que EJECUTA las fases del worldgen: sin esta columna la atribucion de CPU
            // no lo veia (ms_worldgen=0) y no se podia separar el worldgen del render.
            {"organellium-sched", "ms_sched"},
    };

    private final boolean enabled;
    private Thread samplerThread;
    private volatile boolean running;

    // Agregados para el summary del harness.
    private long samples;
    private double cpuSum, cpuMax;
    private double gpuSum, gpuMax;
    private boolean gpuAvailable = true;

    private CpuGpuTimelineProfiler() {
        this.enabled = Boolean.getBoolean("organellium.profile.timeline");
    }

    public static CpuGpuTimelineProfiler getInstance() {
        return INSTANCE;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Idempotente; no-op sin el flag o si ya corre. Llamable desde cualquier hilo. */
    public synchronized void ensureStarted() {
        if (!enabled || running) {
            return;
        }
        running = true;
        samplerThread = new Thread(this::samplerLoop, "organellium-timeline");
        samplerThread.setDaemon(true);
        samplerThread.start();
        LOGGER.info("[Timeline] CPU/GPU timeline profiler ON → build/cpu-gpu-timeline.csv");
    }

    private void samplerLoop() {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        com.sun.management.OperatingSystemMXBean os =
                (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

        try (var w = Files.newBufferedWriter(CSV_PATH, StandardCharsets.UTF_8)) {
            LOGGER.info("[Timeline] CSV → {}", CSV_PATH.toAbsolutePath());
            w.write("t_s,cpu_pct,gpu_pct,gpu_mem_mb,ms_server,ms_worldgen,ms_render,ms_workers,ms_sched\n");
            long t0 = System.currentTimeMillis();
            // Snapshot previo de CPU-time por grupo (para deltas).
            long[] prev = snapshotThreadCpu(threads);
            while (running) {
                try {
                    Thread.sleep(INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
                long[] now = snapshotThreadCpu(threads);

                double cpuPct = os.getProcessCpuLoad() * 100.0;
                if (cpuPct < 0) {
                    cpuPct = 0; // -1 = no disponible en algunas plataformas
                }
                String gpu = pollGpu();

                StringBuilder line = new StringBuilder(128);
                line.append((System.currentTimeMillis() - t0) / 1000.0).append(',')
                        .append(String.format(Locale.ROOT, "%.1f", cpuPct)).append(',')
                        .append(gpu);
                for (int g = 0; g < THREAD_GROUPS.length; g++) {
                    if (g > 0 && THREAD_GROUPS[g][1].equals(THREAD_GROUPS[g - 1][1])) {
                        continue; // columna ya escrita (dos prefijos → misma columna)
                    }
                    // [DELTA] (2026-10-21) La columna se SUMA entre los prefijos que la
                    // comparten: antes la columna `ms_workers` solo llevaba el acumulador de
                    // "Worker-Main" y el pool del worldgen ("organellium-worldgen-N") quedaba
                    // INVISIBLE (su CPU no aparecia en ninguna columna).
                    long deltaNs = 0;
                    for (int k = 0; k < THREAD_GROUPS.length; k++) {
                        if (THREAD_GROUPS[k][1].equals(THREAD_GROUPS[g][1])) {
                            deltaNs += Math.max(0, now[k] - prev[k]);
                        }
                    }
                    line.append(',').append(deltaNs / 1_000_000);
                }
                try {
                    w.write(line.toString());
                    w.write('\n');
                    w.flush();
                } catch (IOException io) {
                    LOGGER.warn("[Timeline] no pude escribir CSV: {}", io.toString());
                    return;
                }

                samples++;
                cpuSum += cpuPct;
                cpuMax = Math.max(cpuMax, cpuPct);
                parseGpuForSummary(gpu);
                prev = now;
            }
        } catch (IOException e) {
            LOGGER.warn("[Timeline] fallo abriendo CSV: {}", e.toString());
        }
    }

    /** CPU-time acumulado (ns) por grupo de hilos; índice alineado con THREAD_GROUPS. */
    private long[] snapshotThreadCpu(ThreadMXBean bean) {
        long[] out = new long[THREAD_GROUPS.length];
        long[] ids = bean.getAllThreadIds();
        ThreadInfo[] infos = bean.getThreadInfo(ids);
        for (int i = 0; i < ids.length; i++) {
            if (infos[i] == null) {
                continue;
            }
            String name = infos[i].getThreadName();
            long cpuNs = bean.getThreadCpuTime(ids[i]);
            if (cpuNs < 0) {
                continue;
            }
            for (int g = 0; g < THREAD_GROUPS.length; g++) {
                if (name.startsWith(THREAD_GROUPS[g][0])) {
                    out[g] += cpuNs;
                    break;
                }
            }
        }
        return out;
    }

    /**
     * Consulta nvidia-smi una vez: "util.gpu %, mem MB". Devuelve "n/a,n/a" si
     * no hay GPU NVIDIA o la herramienta no existe (marca gpuAvailable=false).
     */
    private String pollGpu() {
        if (!gpuAvailable) {
            return "n/a,n/a";
        }
        try {
            Process p = new ProcessBuilder("nvidia-smi",
                    "--query-gpu=utilization.gpu,memory.used",
                    "--format=csv,noheader,nounits")
                    .redirectErrorStream(true)
                    .start();
            String out;
            try (var is = p.getInputStream()) {
                out = new String(is.readAllBytes(), StandardCharsets.UTF_8).trim();
            }
            p.waitFor();
            if (out.isEmpty() || out.contains("Not Supported") || out.contains("n/a")) {
                gpuAvailable = false;
                return "n/a,n/a";
            }
            // "45, 2048" → normalizamos espacios.
            return out.replaceAll("\\s+", "");
        } catch (IOException | InterruptedException e) {
            gpuAvailable = false;
            LOGGER.info("[Timeline] nvidia-smi no disponible — GPU fuera del timeline ({})",
                    e.getClass().getSimpleName());
            return "n/a,n/a";
        }
    }

    private void parseGpuForSummary(String gpuField) {
        if (!gpuAvailable || gpuField.equals("n/a,n/a")) {
            return;
        }
        try {
            String[] parts = gpuField.split(",");
            double util = Double.parseDouble(parts[0]);
            gpuSum += util;
            gpuMax = Math.max(gpuMax, util);
        } catch (RuntimeException ignored) {
            // parsing defensivo: una línea rara no tumba el profiler
        }
    }

    /** Línea resumen para el log periódico del harness. */
    public synchronized String summaryLine() {
        if (!enabled || samples == 0) {
            return "[Timeline] inactivo";
        }
        double gpuAvg = gpuAvailable && samples > 0 ? gpuSum / samples : -1;
        String gpuPart = gpuAvg >= 0
                ? String.format(Locale.ROOT, "GPU avg=%.0f%% max=%.0f%%", gpuAvg, gpuMax)
                : "GPU=n/a";
        return String.format(Locale.ROOT,
                "[Timeline] n=%d CPU avg=%.0f%% max=%.0f%% | %s",
                samples, cpuSum / samples, cpuMax, gpuPart);
    }

    public List<String> threadGroupsDebug() {
        List<String> names = new ArrayList<>();
        for (String[] g : THREAD_GROUPS) {
            names.add(g[0] + "→" + g[1]);
        }
        return names;
    }
}
