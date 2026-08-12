package team.visceral.cytoplasm.profiling;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Attributes runtime CPU cost to mixin handlers and their owning mods.
 *
 * <p>Startup transformers (Systrace) measure <em>transformation</em> cost; nobody measures
 * the <em>runtime</em> cost of injected handlers in hot paths ({@code modid$method}).
 * This sampler collects stack traces from a background thread (async-profiler style),
 * then attributes frames to the mod that owns each handler.</p>
 *
 * <p>Attribution model:</p>
 * <ul>
 *   <li>A handler frame looks like {@code team.visceral.organellium.impl.mixin.X.MixinX.organellium$onY}
 *       (mod prefix + {@code $} + handler name).</li>
 *   <li>Non-handler frames inside a known mod package are attributed to that mod as "direct".</li>
 *   <li>Everything else is "minecraft/other".</li>
 * </ul>
 *
 * <p>Pure logic: sampling is driven by the caller; {@link #consumeSample(String[])} accepts
 * any stack trace. The sampler never touches threads or agents itself.</p>
 */
// [DELTA] — Cytoplasm: mixin runtime attribution (F7).
public class MixinRuntimeSampler {

    /** Mod prefixes we recognise as handler owners (the "modid$" part of handler names). */
    private final String[] modPrefixes;

    /** Handler key (class.method) → sample count. */
    private final Map<String, Long> handlerCounts = new LinkedHashMap<>();

    /** Mod id → handler sample count. */
    private final Map<String, Long> modCounts = new LinkedHashMap<>();

    private long totalSamples;

    public MixinRuntimeSampler(String... modPrefixes) {
        this.modPrefixes = modPrefixes.clone();
    }

    /**
     * Consumes one stack trace sample. Frames are provided top-of-stack first
     * (innermost call last is fine too — we look for any handler frame).
     */
    public void consumeSample(String... frames) {
        totalSamples++;
        String foundHandler = null;
        String foundMod = null;

        for (String frame : frames) {
            int dollar = frame.indexOf('$');
            if (dollar < 0) {
                continue;
            }
            // Handler frames look like: <mod>.mixin.X.XxxMixin.modid$handler
            // The token before '$' ends with the mixin class; the mod is the leading package.
            for (String prefix : modPrefixes) {
                if (frame.startsWith(prefix)) {
                    foundMod = prefix;
                    break;
                }
            }
            if (foundMod != null) {
                foundHandler = frame.substring(frame.lastIndexOf('.') + 1);
                break;
            }
        }

        if (foundHandler == null) {
            return;
        }
        handlerCounts.merge(foundHandler, 1L, Long::sum);
        modCounts.merge(foundMod, 1L, Long::sum);
    }

    /** Total samples consumed. */
    public long totalSamples() {
        return totalSamples;
    }

    /** Top handler frames by sample count. */
    public List<Map.Entry<String, Long>> topHandlers(int limit) {
        var sorted = new ArrayList<>(handlerCounts.entrySet());
        sorted.sort(Map.Entry.<String, Long>comparingByValue().reversed());
        return sorted.subList(0, Math.min(limit, sorted.size()));
    }

    /** Per-mod handler sample counts, sorted descending. */
    public List<Map.Entry<String, Long>> modsBySamples() {
        var sorted = new ArrayList<>(modCounts.entrySet());
        sorted.sort(Map.Entry.<String, Long>comparingByValue().reversed());
        return sorted;
    }

    /** Percentage of total samples attributed to a mod's handlers. */
    public double modShare(String modId) {
        if (totalSamples == 0) {
            return 0.0;
        }
        return (modCounts.getOrDefault(modId, 0L) * 100.0) / totalSamples;
    }

    public void reset() {
        handlerCounts.clear();
        modCounts.clear();
        totalSamples = 0;
    }

    /**
     * Human-readable report: "the X% of your tick is consumed by N handlers of mod Y".
     */
    public String report(int topHandlers) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "Mixin runtime attribution (samples=%d):", totalSamples));
        for (var entry : modsBySamples()) {
            sb.append(String.format(Locale.ROOT, " %s=%.1f%%", entry.getKey(), modShare(entry.getKey())));
        }
        sb.append("\nTop handlers:");
        for (var entry : topHandlers(topHandlers)) {
            long count = entry.getValue();
            double pct = totalSamples == 0 ? 0.0 : (count * 100.0) / totalSamples;
            sb.append(String.format(Locale.ROOT, "\n  %s: %d (%.1f%%)", entry.getKey(), count, pct));
        }
        return sb.toString();
    }
}
