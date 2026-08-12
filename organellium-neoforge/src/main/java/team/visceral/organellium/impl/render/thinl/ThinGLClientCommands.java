package team.visceral.organellium.impl.render.thinl;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * Client commands for inspecting and controlling the ThinGL state tracker.
 *
 * <p>Usage:
 * <ul>
 *   <li>{@code /organellium thigl status} — show ThinGL state</li>
 *   <li>{@code /organellium thigl metrics} — show metrics report</li>
 *   <li>{@code /organellium thigl metrics on|off} — toggle metrics at runtime</li>
 *   <li>{@code /organellium thigl reset} — reset metrics counters</li>
 * </ul>
 */
// [DELTA] — Módulo ThinGL: comandos legacy /thigl para inspección del tracker.
// Expuestos también bajo /organellium thigl status|metrics|reset.
public final class ThinGLClientCommands {
    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("organellium")
                .then(Commands.literal("thigl")
                        .then(Commands.literal("metrics")
                                .executes(context -> {
                                    context.getSource().sendSuccess(() -> Component.literal(buildMetricsReport()), false);
                                    return 1;
                                })
                                .then(Commands.argument("enabled", BoolArgumentType.bool())
                                        .executes(context -> {
                                            boolean enabled = BoolArgumentType.getBool(context, "enabled");
                                            ThinGLConfig.setMetricsEnabled(enabled);
                                            // Reset counters so the next report shows fresh data
                                            if (enabled) {
                                                ThinGL.getInstance().metrics().reset();
                                            }
                                            context.getSource().sendSuccess(
                                                    () -> Component.literal("ThinGL metrics " + (enabled ? "enabled" : "disabled") + "."),
                                                    false);
                                            return 1;
                                        })))
                        .then(Commands.literal("status")
                                .executes(context -> {
                                    context.getSource().sendSuccess(() -> Component.literal(buildStatusReport()), false);
                                    return 1;
                                }))
                        .then(Commands.literal("reset")
                                .executes(context -> {
                                    ThinGL.getInstance().metrics().reset();
                                    context.getSource().sendSuccess(() -> Component.literal("ThinGL metrics reset."), false);
                                    return 1;
                                }))));
    }

    private static String buildMetricsReport() {
        ThinGLMetrics metrics = ThinGL.getInstance().metrics();

        StringBuilder builder = new StringBuilder();
        builder.append("ThinGL metrics (last reset → now)\n");
        builder.append("  Enabled: ").append(ThinGLConfig.enabled()).append('\n');
        builder.append("  Metrics collection: ").append(ThinGLConfig.metrics()).append('\n');
        builder.append("  Total state calls: ").append(metrics.issuedCalls() + metrics.redundantCalls()).append('\n');
        builder.append("  Issued: ").append(metrics.issuedCalls()).append('\n');
        builder.append("  Redundant: ").append(metrics.redundantCalls()).append('\n');
        builder.append(String.format("  Saved ratio: %.2f%%\n", metrics.savedRatio() * 100.0));

        builder.append("  By category:\n");
        for (ThinGLMetrics.Category category : ThinGLMetrics.Category.values()) {
            long issued = metrics.issuedCalls(category);
            long redundant = metrics.redundantCalls(category);
            long total = issued + redundant;
            double ratio = total == 0 ? 0.0 : (double) redundant / total;
            builder.append(String.format("    %-12s total=%6d issued=%6d redundant=%6d saved=%5.1f%%\n",
                    category.name().toLowerCase(), total, issued, redundant, ratio * 100.0));
        }

        return builder.toString().trim();
    }

    private static String buildStatusReport() {
        StringBuilder builder = new StringBuilder();
        builder.append("ThinGL status:\n");
        builder.append("  Enabled: ").append(ThinGLConfig.enabled()).append('\n');
        builder.append("  Metrics: ").append(ThinGLConfig.metrics()).append('\n');
        builder.append("  Max texture units: ").append(ThinGLConfig.maxTextureUnits()).append('\n');
        builder.append("  Tracker class: ").append(ThinGL.getInstance().tracker().getClass().getSimpleName());
        return builder.toString().trim();
    }
}
