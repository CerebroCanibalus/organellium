package team.visceral.organellium.impl.server;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import team.visceral.cytoplasm.telemetry.ServerChunkMetrics;
import team.visceral.cytoplasm.telemetry.TickProfiler;

/**
 * Server-side harness (F7): connects Cytoplasm telemetry to the integrated server.
 *
 * <p>Measures TPS/MSPT via {@link ServerTickEvent} and per-phase worldgen cost via
 * {@link ServerChunkMetrics} (fed by {@code ChunkStatusTaskMixin}). This is the
 * measurement base that decides the Engine (F8) — without it, every claim about
 * worldgen speed is rumor.</p>
 *
 * <p>Registered on the GAME bus (NeoForge.EVENT_BUS) by {@code Organellium}.</p>
 */
// [DELTA] — F7: harness server (TPS/mSPT + telemetría por-fase worldgen).
public class OrganelliumServerHarness {
    private static final OrganelliumServerHarness INSTANCE = new OrganelliumServerHarness();

    private final TickProfiler tickProfiler = new TickProfiler();
    private final ServerChunkMetrics chunkMetrics =
            new ServerChunkMetrics(ServerChunkMetrics.vanillaChunkStatusPhases());

    private boolean enabled;

    private OrganelliumServerHarness() {
    }

    public static OrganelliumServerHarness getInstance() {
        return INSTANCE;
    }

    /** Enables the harness. Called once on mod load; stays on for the process. */
    public void enable() {
        this.enabled = true;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public TickProfiler tickProfiler() {
        return tickProfiler;
    }

    public ServerChunkMetrics chunkMetrics() {
        return chunkMetrics;
    }

    @SubscribeEvent
    public void onServerTickPre(ServerTickEvent.Pre event) {
        if (!enabled) {
            return;
        }
        tickProfiler.beginTick();
    }

    @SubscribeEvent
    public void onServerTickPost(ServerTickEvent.Post event) {
        if (!enabled) {
            return;
        }
        tickProfiler.endTick();
    }

    /** Human-readable server health report for {@code /organellium server status}. */
    public String report() {
        return "Server harness: " + tickProfiler.report() + "\n" + chunkMetrics.phaseBreakdown();
    }
}
