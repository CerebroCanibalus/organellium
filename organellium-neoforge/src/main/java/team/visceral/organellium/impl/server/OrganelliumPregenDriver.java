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
 * vanilla 32-chunk cap by force-ticketing every chunk in a Chebyshev radius.
 *
 * <p>Why this exists: vanilla caps the player view distance at 32 chunks and only
 * generates chunks around a player ticket. To measure - and later to serve - a
 * distant view (up to {@link #MAX_RADIUS} = 128 chunks) the server needs a
 * player-independent generation driver. This is that driver: it adds one
 * {@link #PREGEN_TICKET} region ticket (level 33 = FULL, NOT ticking) per chunk,
 * then counts how many reach FULL and reports chunks/second.</p>
 *
 * <p>Measured metric: {@code chunksPerSec} = target chunks that reached FULL
 * divided by wall-clock seconds. This is a THROUGHPUT metric (multiplayer-first):
 * it saturates the worldgen pipeline instead of measuring single-chunk latency.</p>
 *
 * <p>Kill switch / cleanup: {@link #stop()} removes every ticket. The driver never
 * runs automatically - it must be started by {@code /organellium pregen <radius>}
 * or by the benchmark autopilot request file ({@code mode=pregen}).</p>
 */
public final class OrganelliumPregenDriver {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Pregen");
    private static final OrganelliumPregenDriver INSTANCE = new OrganelliumPregenDriver();

    /**
     * Ticket propio (NO {@code TicketType.FORCED}): evita solaparse con `/forceload`
     * (que usa nivel 31 = ENTITY_TICKING). Nivel 33 = FULL sin ticking, que es lo que
     * queremos medir (worldgen puro, sin simulacion de bloques/entidades).
     */
    private static final TicketType<ChunkPos> PREGEN_TICKET =
            TicketType.create("organellium_pregen", Comparator.comparingLong(ChunkPos::toLong));

    /** Hard cap: the largest view radius the driver will generate. */
    public static final int MAX_RADIUS = 128;
    /** Tickets added per server tick: avoids a single-tick hitch when radius is large. */
    private static final int TICKETS_PER_TICK = 4096;
    /** Progress scan period (ticks). */
    private static final int SCAN_INTERVAL_TICKS = 20;

    public static OrganelliumPregenDriver getInstance() {
        return INSTANCE;
    }

    private volatile boolean active;
    private volatile boolean done;
    private volatile int radius;
    private volatile int total;
    private volatile int generated;
    private volatile long startNanos;
    private volatile long endNanos;
    private volatile double chunksPerSec;

    private ServerLevel level;
    private List<ChunkPos> targets = List.of();
    private int ticketCursor;
    private boolean ticketsComplete;
    private long[] remaining = new long[0];
    private int remainingCount;
    private int scanCountdown;

    private OrganelliumPregenDriver() {
    }

    /** True while a pregen run is in flight. */
    public boolean isActive() {
        return active;
    }

    /** True once a pregen run reached 100% (until the next start/stop). */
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
        return generated;
    }

    public double chunksPerSec() {
        return chunksPerSec;
    }

    /** Starts a run on {@code level} with a Chebyshev radius in [1, {@link #MAX_RADIUS}]. */
    public synchronized boolean start(ServerLevel level, int requestedRadius) {
        if (active) {
            return false;
        }
        int r = Math.max(1, Math.min(MAX_RADIUS, requestedRadius));
        this.level = level;
        this.radius = r;
        this.targets = buildTargets(r);
        this.total = this.targets.size();
        this.remaining = new long[this.total];
        for (int i = 0; i < this.total; i++) {
            this.remaining[i] = this.targets.get(i).toLong();
        }
        this.remainingCount = this.total;
        this.generated = 0;
        this.ticketCursor = 0;
        this.ticketsComplete = false;
        this.scanCountdown = SCAN_INTERVAL_TICKS;
        this.startNanos = System.nanoTime();
        this.endNanos = 0L;
        this.chunksPerSec = 0.0;
        this.done = false;
        this.active = true;
        LOGGER.info("[Pregen] START radius={} total={} chunks (Chebyshev view; vanilla cap is 32)", r, this.total);
        return true;
    }

    /** Cancels the run and removes every ticket added so far. */
    public synchronized void stop() {
        if (level != null) {
            for (int i = 0; i < ticketCursor; i++) {
                ChunkPos p = targets.get(i);
                level.getChunkSource().removeRegionTicket(PREGEN_TICKET, p, 0, p);
            }
        }
        LOGGER.info("[Pregen] STOP (released {} tickets)", ticketCursor);
        active = false;
        done = false;
        targets = List.of();
        remaining = new long[0];
        remainingCount = 0;
        ticketCursor = 0;
        total = 0;
        generated = 0;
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

        if (!ticketsComplete) {
            int end = Math.min(ticketCursor + TICKETS_PER_TICK, total);
            for (int i = ticketCursor; i < end; i++) {
                ChunkPos p = targets.get(i);
                lvl.getChunkSource().addRegionTicket(PREGEN_TICKET, p, 0, p);
            }
            ticketCursor = end;
            if (ticketCursor >= total) {
                ticketsComplete = true;
                LOGGER.info("[Pregen] tickets queued: {} ({}ms). Generation saturating...",
                        total, (now - startNanos) / 1_000_000L);
            }
        }

        if (--scanCountdown > 0) {
            return;
        }
        scanCountdown = SCAN_INTERVAL_TICKS;

        // Shrinkable scan: check only chunks that are not FULL yet.
        int i = 0;
        while (i < remainingCount) {
            long key = remaining[i];
            if (lvl.getChunkSource().getChunkNow(ChunkPos.getX(key), ChunkPos.getZ(key)) != null) {
                remaining[i] = remaining[remainingCount - 1];
                remainingCount--;
                generated++;
            } else {
                i++;
            }
        }

        double elapsedSec = (now - startNanos) / 1e9;
        double rate = generated / Math.max(elapsedSec, 1e-9);
        double eta = rate > 1e-9 ? remainingCount / rate : 0.0;
        LOGGER.info("[Pregen] progress={}/{} remaining={} elapsed={}s rate={} chunksPerSec eta={}s ticketsQueued={}",
                generated, total, remainingCount,
                fmt(elapsedSec), fmt(rate), fmt(eta), ticketCursor);

        if (ticketsComplete && remainingCount == 0) {
            finish(now);
        }
    }

    private void finish(long now) {
        active = false;
        done = true;
        endNanos = now;
        double elapsedSec = (now - startNanos) / 1e9;
        chunksPerSec = total / Math.max(elapsedSec, 1e-9);
        LOGGER.info("[Pregen] DONE radius={} total={} elapsed={}s chunksPerSec={}",
                radius, total, fmt(elapsedSec), fmt(chunksPerSec));
    }

    /** Human-readable status for {@code /organellium pregen status}. */
    public String report() {
        if (done) {
            return "Pregen DONE radius=" + radius + " total=" + total
                    + " elapsed=" + fmt((endNanos - startNanos) / 1e9) + "s"
                    + " chunksPerSec=" + fmt(chunksPerSec);
        }
        if (active) {
            double elapsedSec = (System.nanoTime() - startNanos) / 1e9;
            double rate = generated / Math.max(elapsedSec, 1e-9);
            return "Pregen RUNNING radius=" + radius + " generated=" + generated + "/" + total
                    + " elapsed=" + fmt(elapsedSec) + "s rate=" + fmt(rate) + " chunksPerSec";
        }
        return "Pregen idle (max radius " + MAX_RADIUS + ").";
    }

    /**
     * Target list: every chunk in the Chebyshev square of side {@code 2r+1},
     * ordered by squared distance to the origin so nearby chunks are ticketed
     * (and complete) first - monotonic progress and a stable view.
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
