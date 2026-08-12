package team.visceral.organellium.impl.cauce.metrics;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import team.visceral.organellium.impl.cauce.CauceConfig;
import team.visceral.organellium.impl.cauce.CauceOrchestrator;
import team.visceral.organellium.impl.cauce.gametest.CauceGameTestSession;

// [DELTA] — Módulo Cauce: comandos legacy /cauce para inspección del scheduler.
// Expuestos también bajo /organellium cauce status|metrics|gametest.
public class CauceClientCommands {
    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("cauce")
                .then(Commands.literal("metrics")
                        .executes(context -> {
                            CommandSourceStack source = context.getSource();
                            source.sendSuccess(() -> ChunkLifecycleMetrics.getInstance().currentReport(), false);
                            return 1;
                        }))
                .then(Commands.literal("status")
                        .executes(context -> {
                            CommandSourceStack source = context.getSource();
                            source.sendSuccess(() -> buildStatusReport(), false);
                            return 1;
                        }))
                .then(Commands.literal("gametest")
                        .then(Commands.literal("start")
                                .executes(context -> {
                                    CauceGameTestSession.getInstance().start();
                                    context.getSource().sendSuccess(() -> Component.literal("Cauce GameTest session started. Check latest.log for per-section latencies."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("stop")
                                .executes(context -> {
                                    CauceGameTestSession.getInstance().stop();
                                    context.getSource().sendSuccess(() -> Component.literal("Cauce GameTest session stopped. Use /cauce gametest report."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("report")
                                .executes(context -> {
                                    String report = CauceGameTestSession.getInstance().buildReport();
                                    context.getSource().sendSuccess(() -> Component.literal(report), false);
                                    return 1;
                                }))));
    }

    private static Component buildStatusReport() {
        var compatibility = team.visceral.organellium.impl.compat.OrganelliumCompat.manager();
        boolean propertyEnabled = Boolean.getBoolean("organellium.cauce.enabled");
        boolean runtimeDisabled = CauceConfig.isRuntimeDisabled();
        boolean forced = compatibility.isForced();
        boolean active = CauceOrchestrator.getInstance() != null;

        var builder = new StringBuilder();
        builder.append("Cauce Chunk Renderer status:\n");
        builder.append("  Enabled by property: ").append(propertyEnabled).append('\n');
        builder.append("  Runtime disabled: ").append(runtimeDisabled).append('\n');
        builder.append("  Force override: ").append(forced).append('\n');
        builder.append("  Active: ").append(active).append('\n');

        var issues = compatibility.scan();
        if (issues.isEmpty()) {
            builder.append("  Compatibility: no known conflicts");
        } else {
            builder.append("  Compatibility issues (").append(issues.size()).append("):\n");
            for (var issue : issues) {
                builder.append("    [").append(issue.level().displayName()).append("] ")
                        .append(issue.modId()).append(": ").append(issue.message()).append('\n');
            }
        }

        return Component.literal(builder.toString().trim());
    }
}
