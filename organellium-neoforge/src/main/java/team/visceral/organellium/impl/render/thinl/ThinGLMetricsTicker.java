package team.visceral.organellium.impl.render.thinl;

import net.minecraft.client.Minecraft;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Periodically logs ThinGL metrics and FPS when collection is enabled.
 *
 * <p>This avoids requiring the player to type a command to see whether ThinGL is actually
 * eliminating redundant state changes. The log interval is intentionally conservative (5s)
 * to avoid spamming the console.</p>
 */
// [DELTA] — Módulo ThinGL: ticker periódico que publica métricas del tracker.
public final class ThinGLMetricsTicker {
    private static final Logger LOGGER = LogManager.getLogger("ThinGLMetrics");
    private static final int LOG_INTERVAL_TICKS = 100; // 5 seconds at 20 TPS

    private int tickCounter;

    public ThinGLMetricsTicker() {
        NeoForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onClientTick(ClientTickEvent.Post event) {
        if (!ThinGLConfig.metrics()) {
            return;
        }

        if (++this.tickCounter < LOG_INTERVAL_TICKS) {
            return;
        }

        this.tickCounter = 0;
        this.logMetrics();
    }

    private void logMetrics() {
        ThinGLMetrics metrics = ThinGL.getInstance().metrics();

        long issued = metrics.issuedCalls();
        long redundant = metrics.redundantCalls();
        long total = issued + redundant;
        double saved = total == 0 ? 0.0 : (double) redundant / total;

        StringBuilder builder = new StringBuilder();
        builder.append(String.format("FPS=%d | ThinGL state calls: total=%d issued=%d redundant=%d saved=%.2f%%",
                Minecraft.getInstance().getFps(), total, issued, redundant, saved * 100.0));

        for (ThinGLMetrics.Category category : ThinGLMetrics.Category.values()) {
            long catIssued = metrics.issuedCalls(category);
            long catRedundant = metrics.redundantCalls(category);
            long catTotal = catIssued + catRedundant;

            if (catTotal == 0) {
                continue;
            }

            double catSaved = (double) catRedundant / catTotal;
            builder.append(String.format(" | %s=%d/%d (%.1f%%)",
                    category.name().toLowerCase(), catRedundant, catTotal, catSaved * 100.0));
        }

        LOGGER.info(builder.toString());
    }
}
