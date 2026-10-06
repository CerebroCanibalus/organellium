// [DELTA] Organellium (2026-09-19) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Pregen driver (FASE D / "distant view"): generates a chunk view LARGER than the
 * vanilla 32-chunk cap.
 *
 * <h2>Por que existe</h2>
 * <p>Vanilla limita la view distance a 32 chunks y solo genera chunks alrededor de
 * un ticket de jugador. Para medir - y mas adelante servir - una vista distante
 * (hasta {@link #MAX_RADIUS} = 128) el servidor necesita un driver de generacion
 * independiente del jugador. Ese es este driver.</p>
 *
 * <h2>Por que ventana acotada y NO un flood plano (aprendido a golpes 2026-09-19)</h2>
 * <p>La primera version metia un ticket nivel 33 (FULL) por chunk para TODA el area
 * de golpe. Eso parecia lo natural, pero vanilla {@code ChunkGenerationTask} NO
 * escala asi:</p>
 * <pre>
 *   scheduleLayer(status):
 *     for x in [pos-r .. pos+r]:            // r = radio acumulado de la capa
 *       for z in [...]:
 *         scheduleChunkInLayer(status, cache.get(x,z));   // applyStep POR VECINO
 * </pre>
 * <p>Cada tarea ejecuta su capa sobre todo el vecindario y <b>queda esperando los
 * futures de vecinos que a su vez esperan</b>. Con un nivel plano (todos 33) no hay
 * direccion: el fan-out es O(N*r^2) y el trabajo se multiplica. Vanilla evita esto
 * con el <b>gradiente</b> del ticket de jugador (nivel = 26 + distancia): los chunks
 * internos terminan antes y ya estan listos cuando los externos los necesitan.</p>
 * <p>Medido: radio 4 (81 chunks, ~81 en vuelo) = 65 chunks/s; radio 32 con 4096 en
 * vuelo = 1.6 chunks/s (los 11 Worker-Main quemaban 374s de CPU para 90 chunks).</p>
 * <p>Fix: mantener solo {@link #MAX_INFLIGHT} chunks vivos a la vez y liberar el
 * ticket en cuanto alcanzan FULL. El vecindario del chunk recien completado queda
 * sostenido por la propagacion de sus vecinos aun en vuelo (mismo nivel de status
 * que necesitan), asi que no se descarga ni regenera: la ventana avanza como un
 * frente de onda y la memoria queda O(ventana) en vez de O(radio^2).</p>
 *
 * <h2>Metrica</h2>
 * <p>{@code chunksPerSec} = chunks que alcanzaron FULL / segundos. Es THROUGHPUT
 * (multiplayer-first), no latencia single-chunk.</p>
 *
 * <p>Kill switch: {@link #stop()} libera los tickets vivos. El driver nunca corre
 * solo; lo arrancan {@code /organellium pregen <radius>} o el autopilot del harness
 * ({@code mode=pregen}).</p>
 */
public final class OrganelliumPregenDriver {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Pregen");
    private static final OrganelliumPregenDriver INSTANCE = new OrganelliumPregenDriver();

    /**
     * Ticket propio (NO {@code TicketType.FORCED}): evita solaparse con `/forceload`
     * (que usa nivel 31 = ENTITY_TICKING). Nivel 33 = FULL sin ticking: worldgen puro,
     * sin simulacion de bloques/entidades.
     */
    private static final TicketType<ChunkPos> PREGEN_TICKET =
            TicketType.create("organellium_pregen", Comparator.comparingLong(ChunkPos::toLong));

    /** Hard cap: la vista mas grande que el driver genera. */
    public static final int MAX_RADIUS = 128;
    /**
     * Chunks con ticket vivo a la vez. Calibrado contra la explosion O(N*r^2) de
     * {@code ChunkGenerationTask}: con ~100 en vuelo el frente de onda se comporta
     * como un pregen normal (decenas de chunks/s); con miles, colapsa a ~1.6 ch/s.
     *
     * <p><b>E1 (2026-10-06, deshardcodeado)</b>: flag {@code organellium.pregen.window}
     * (default 128 = valor calibrado, clamp 32..4096). Motivo: el diagnostico de
     * paralelismo midio que un chunk espera el 98.5% de su residencia (1.57s en la
     * ventana vs 23ms de trabajo efectivo) y la ventana 11x11 con fanout=11 de la
     * piramide avanza casi lockstep. El A/B 128 vs 256 mide si el ancho del frente
     * de onda es el pacer.</p>
     */
    private static final int MAX_INFLIGHT = Math.max(32, Math.min(4096,
            Integer.getInteger("organellium.pregen.window", 128)));
    /** Tick del log de progreso (20 ticks = 1s @ 20 TPS). */
    private static final int LOG_INTERVAL_TICKS = 20;

    public static OrganelliumPregenDriver getInstance() {
        return INSTANCE;
    }

    private volatile boolean active;
    private volatile boolean done;
    private volatile int radius;
    private volatile int total;
    private volatile int completed;
    private volatile int admitted;
    private volatile long startNanos;
    private volatile long endNanos;
    private volatile double chunksPerSec;

    private ServerLevel level;
    private List<ChunkPos> targets = List.of();
    /** Indices de targets admitidos que aun NO alcanzaron FULL (swap-remove O(1)). */
    private int[] remainingIdx = new int[0];
    private int remainingCount;
    private int ticksSinceLog;

    private OrganelliumPregenDriver() {
    }

    public boolean isActive() {
        return active;
    }

    /** True una vez que el run llego a 100% (hasta el siguiente start/stop). */
    public boolean isDone() {
        return done;
    }

    public int radius() {
        return radius;
    }

    public int total() {
        return total;
    }

    public int generated() {
        return completed;
    }

    public double chunksPerSec() {
        return chunksPerSec;
    }

    /** Arranca un run en {@code level} con radio Chebyshev en [1, {@link #MAX_RADIUS}]. */
    public synchronized boolean start(ServerLevel level, int requestedRadius) {
        if (active) {
            return false;
        }
        int r = Math.max(1, Math.min(MAX_RADIUS, requestedRadius));
        this.level = level;
        this.radius = r;
        this.targets = buildTargets(r);
        this.total = this.targets.size();
        this.remainingIdx = new int[this.total];
        this.remainingCount = 0;
        this.completed = 0;
        this.admitted = 0;
        this.ticksSinceLog = 0;
        this.startNanos = System.nanoTime();
        this.endNanos = 0L;
        this.chunksPerSec = 0.0;
        this.done = false;
        this.active = true;
        // Arranca la diseccion por fase (count+total, hojas sin doble conteo).
        PregenPhaseStats.getInstance().enable();
        Runtime rt = Runtime.getRuntime();
        LOGGER.info("[Pregen] START radius={} total={} chunks (Chebyshev view; vanilla cap 32) "
                        + "window={} heap={}/{}MB",
                r, this.total, MAX_INFLIGHT,
                (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L),
                rt.maxMemory() / (1024L * 1024L));
        return true;
    }

    /** Cancela el run y libera todos los tickets vivos. */
    public synchronized void stop() {
        int released = 0;
        if (level != null) {
            for (int i = 0; i < remainingCount; i++) {
                ChunkPos p = targets.get(remainingIdx[i]);
                level.getChunkSource().removeRegionTicket(PREGEN_TICKET, p, 0, p);
                released++;
            }
        }
        LOGGER.info("[Pregen] STOP (released {} tickets, completed {}/{})", released, completed, total);
        PregenPhaseStats.getInstance().disable();
        active = false;
        done = false;
        targets = List.of();
        remainingIdx = new int[0];
        remainingCount = 0;
        admitted = 0;
        completed = 0;
        total = 0;
    }

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        if (!active) {
            return;
        }
        ServerLevel overworld = event.getServer().overworld();
        if (overworld != level) {
            return;
        }
        tick(overworld);
    }

    private void tick(ServerLevel lvl) {
        long now = System.nanoTime();

        // 1. Contar los admitidos que llegaron a FULL y LIBERAR su ticket. El chunk
        //    queda sostenido por la propagacion de los vecinos aun en vuelo (justo
        //    el status que necesitan), asi que no se descarga ni regenera.
        int i = 0;
        while (i < remainingCount) {
            ChunkPos p = targets.get(remainingIdx[i]);
            if (lvl.getChunkSource().getChunkNow(p.x, p.z) != null) {
                lvl.getChunkSource().removeRegionTicket(PREGEN_TICKET, p, 0, p);
                remainingIdx[i] = remainingIdx[remainingCount - 1];
                remainingCount--;
                completed++;
            } else {
                i++;
            }
        }

        // 2. Admitir mientras haya ventana libre (frente de onda acotado).
        while (admitted < total && (admitted - completed) < MAX_INFLIGHT) {
            int idx = admitted++;
            ChunkPos p = targets.get(idx);
            lvl.getChunkSource().addRegionTicket(PREGEN_TICKET, p, 0, p);
            remainingIdx[remainingCount++] = idx;
        }

        // 3. Log de progreso + recursos.
        if (++ticksSinceLog >= LOG_INTERVAL_TICKS) {
            ticksSinceLog = 0;
            double elapsedSec = (now - startNanos) / 1e9;
            double rate = completed / Math.max(elapsedSec, 1e-9);
            double eta = rate > 1e-9 ? (total - completed) / rate : 0.0;
            Runtime rt = Runtime.getRuntime();
            LOGGER.info("[Pregen] progress={}/{} inflight={} elapsed={}s rate={} chunksPerSec eta={}s "
                            + "heap={}/{}MB",
                    completed, total, admitted - completed,
                    fmt(elapsedSec), fmt(rate), fmt(eta),
                    (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L),
                    rt.maxMemory() / (1024L * 1024L));
        }

        if (completed >= total) {
            finish(now);
        }
    }

    private void finish(long now) {
        active = false;
        done = true;
        endNanos = now;
        long wallNanos = now - startNanos;
        double elapsedSec = wallNanos / 1e9;
        chunksPerSec = total / Math.max(elapsedSec, 1e-9);
        LOGGER.info("[Pregen] DONE radius={} total={} elapsed={}s chunksPerSec={}",
                radius, total, fmt(elapsedSec), fmt(chunksPerSec));
        // Diseccion por proceso: donde se va el tiempo y cuanta concurrencia real hay.
        PregenPhaseStats stats = PregenPhaseStats.getInstance();
        try {
            for (String line : stats.dissection(wallNanos, total).split("\n")) {
                LOGGER.info(line);
            }
        } finally {
            stats.disable();
        }
        // Ribosoma: contadores exclusivos de ore/decoration (idea A, R2).
        // Vacio salvo -Dorganellium.ribosome.stats=true.
        String riboStats = team.visceral.organellium.ribosome.RibosomeStats.dump();
        if (!riboStats.isEmpty()) {
            for (String line : riboStats.split("\n")) {
                LOGGER.info(line);
            }
        }
    }

    /** Estado legible para {@code /organellium pregen status}. */
    public String report() {
        if (done) {
            return "Pregen DONE radius=" + radius + " total=" + total
                    + " elapsed=" + fmt((endNanos - startNanos) / 1e9) + "s"
                    + " chunksPerSec=" + fmt(chunksPerSec);
        }
        if (active) {
            double elapsedSec = (System.nanoTime() - startNanos) / 1e9;
            double rate = completed / Math.max(elapsedSec, 1e-9);
            return "Pregen RUNNING radius=" + radius + " generated=" + completed + "/" + total
                    + " inflight=" + (admitted - completed)
                    + " elapsed=" + fmt(elapsedSec) + "s rate=" + fmt(rate) + " chunksPerSec";
        }
        return "Pregen idle (max radius " + MAX_RADIUS + ").";
    }

    /**
     * Lista de objetivos: el cuadrado Chebyshev de lado {@code 2r+1}, ordenado por
     * distancia al origen. El orden ES el gradiente practico: con la ventana
     * acotada, los chunks cercanos se admiten (y completan) primero, asi el frente
     * de onda crece como un disco y la cola se guarda/descarga sola.
     */
    private static List<ChunkPos> buildTargets(int r) {
        int side = 2 * r + 1;
        List<ChunkPos> list = new ArrayList<>(side * side);
        for (int x = -r; x <= r; x++) {
            for (int z = -r; z <= r; z++) {
                list.add(new ChunkPos(x, z));
            }
        }
        list.sort((a, b) -> {
            int da = a.x * a.x + a.z * a.z;
            int db = b.x * b.x + b.z * b.z;
            return Integer.compare(da, db);
        });
        return list;
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }
}
