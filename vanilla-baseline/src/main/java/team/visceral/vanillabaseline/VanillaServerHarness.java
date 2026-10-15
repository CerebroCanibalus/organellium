// [DELTA] Organellium (2026-10-15) - Module: vanilla-baseline

package team.visceral.vanillabaseline;

import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Server-side telemetry harness for the vanilla baseline (Embeddium).
 * Measures TPS, MSPT, and chunk loading metrics for A/B comparison with Organellium.
 * 
 * <p>This is the equivalent of Organellium's ServerHarness, but for the baseline.
 * It uses NeoForge events to measure server performance without requiring mixins.</p>
 */
public final class VanillaServerHarness {
    private static final Logger LOGGER = LoggerFactory.getLogger("VanillaServerHarness");
    
    private static final VanillaServerHarness INSTANCE = new VanillaServerHarness();
    
    // TPS/MSPT tracking
    private final AtomicLong tickStartNanos = new AtomicLong(0);
    private final AtomicInteger tickCount = new AtomicInteger(0);
    private final AtomicLong totalTickNanos = new AtomicLong(0);
    private final AtomicLong worstTickNanos = new AtomicLong(0);
    
    // Chunk loading tracking
    private final AtomicInteger chunksLoaded = new AtomicInteger(0);
    private final AtomicLong totalChunkLoadNanos = new AtomicLong(0);
    
    private volatile boolean enabled = false;
    private volatile long lastReportTick = 0;
    
    private VanillaServerHarness() {
    }
    
    public static VanillaServerHarness getInstance() {
        return INSTANCE;
    }
    
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        if (enabled) {
            LOGGER.info("[VanillaHarness] Server telemetry enabled");
        }
    }
    
    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        if (!enabled) return;
        
        long now = System.nanoTime();
        long tickStart = tickStartNanos.getAndSet(now);
        
        if (tickStart > 0) {
            long tickDuration = now - tickStart;
            totalTickNanos.addAndGet(tickDuration);
            
            // Update worst tick
            long currentWorst = worstTickNanos.get();
            while (tickDuration > currentWorst) {
                if (worstTickNanos.compareAndSet(currentWorst, tickDuration)) {
                    break;
                }
                currentWorst = worstTickNanos.get();
            }
        }
        
        int ticks = tickCount.incrementAndGet();
        
        // Report every 100 ticks (~5 seconds)
        if (ticks - lastReportTick >= 100) {
            reportAndReset(ticks);
            lastReportTick = ticks;
        }
    }
    
    public void recordChunkLoaded(long loadTimeNanos) {
        if (!enabled) return;
        chunksLoaded.incrementAndGet();
        totalChunkLoadNanos.addAndGet(loadTimeNanos);
    }
    
    private void reportAndReset(int totalTicks) {
        long totalNanos = totalTickNanos.getAndSet(0);
        long worstNanos = worstTickNanos.getAndSet(0);
        int ticks = tickCount.get() - (int)lastReportTick;
        
        if (ticks == 0 || totalNanos == 0) return;
        
        double avgMsptMs = (totalNanos / 1e6) / ticks;
        double worstMsptMs = worstNanos / 1e6;
        double tps = ticks / (totalNanos / 1e9);
        
        int chunks = chunksLoaded.getAndSet(0);
        long chunkLoadNanos = totalChunkLoadNanos.getAndSet(0);
        double avgChunkLoadMs = chunks > 0 ? (chunkLoadNanos / 1e6) / chunks : 0;
        
        LOGGER.info("[VanillaHarness] TPS={:.1f} avgMSPT={:.2f}ms worstMSPT={:.2f}ms chunks={} avgChunkLoad={:.2f}ms",
            tps, avgMsptMs, worstMsptMs, chunks, avgChunkLoadMs);
    }
    
    public void reset() {
        tickStartNanos.set(0);
        tickCount.set(0);
        totalTickNanos.set(0);
        worstTickNanos.set(0);
        chunksLoaded.set(0);
        totalChunkLoadNanos.set(0);
        lastReportTick = 0;
    }
}
