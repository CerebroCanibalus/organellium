package team.visceral.organellium.impl.render.profiling;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * Client-side commands for controlling the {@link RenderPipelineProfiler}.
 *
 * <p>Usage:
 * <ul>
 *   <li>{@code /organellium profile start} — begin capturing render data.</li>
 *   <li>{@code /organellium profile stop} — stop, log the report, and print it to chat.</li>
 *   <li>{@code /organellium profile status} — check whether profiling is active and how many frames were captured.</li>
 *   <li>{@code /organellium profile lightdebug [on|off|toggle]} — toggle lightmap debug visualization.</li>
 * </ul>
 * </p>
 */
// [DELTA] — Módulo Profiling: comandos legacy /profile para el profiler.
// Expuestos también bajo /organellium profile start|stop|status|lightdebug.
public final class RenderProfileClientCommands {
    private RenderProfileClientCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("organellium")
                .then(Commands.literal("profile")
                        .then(Commands.literal("start")
                                .executes(context -> {
                                    RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();

                                    if (profiler.isManualMode()) {
                                        context.getSource().sendFailure(Component.literal(
                                                "Profiling is already running. Use /organellium profile stop first."));
                                        return 0;
                                    }

                                    profiler.startProfiling();
                                    context.getSource().sendSuccess(() -> Component.literal(
                                            "Render profiling started. Move around, then run /organellium profile stop."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("stop")
                                .executes(context -> {
                                    RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();

                                    if (!profiler.isManualMode()) {
                                        context.getSource().sendFailure(Component.literal(
                                                "Profiling is not running. Use /organellium profile start first."));
                                        return 0;
                                    }

                                    String report = profiler.stopProfiling();
                                    if (report == null) {
                                        context.getSource().sendFailure(Component.literal("Failed to stop profiling."));
                                        return 0;
                                    }

                                    sendReportToChat(context.getSource(), report);
                                    return 1;
                                }))
                        .then(Commands.literal("status")
                                .executes(context -> {
                                    RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();

                                    if (profiler.isManualMode()) {
                                        context.getSource().sendSuccess(() -> Component.literal(
                                                "Profiling running: " + profiler.getFrameCount() + " frames captured so far."), false);
                                    } else {
                                        context.getSource().sendSuccess(() -> Component.literal(
                                                "Profiling idle. Use /organellium profile start to capture."), false);
                                    }

                                    return 1;
                                }))
                        .then(Commands.literal("lightdebug")
                                .then(Commands.literal("on")
                                        .executes(context -> {
                                            RenderPipelineProfiler.getInstance().setLightDebug(true);
                                            context.getSource().sendSuccess(() -> Component.literal(
                                                    "Lightmap debug ON. Chunks will recompile with debug shading."), false);
                                            return 1;
                                        }))
                                .then(Commands.literal("off")
                                        .executes(context -> {
                                            RenderPipelineProfiler.getInstance().setLightDebug(false);
                                            context.getSource().sendSuccess(() -> Component.literal(
                                                    "Lightmap debug OFF."), false);
                                            return 1;
                                        }))
                                .then(Commands.literal("toggle")
                                        .executes(context -> {
                                            boolean enabled = RenderPipelineProfiler.getInstance().toggleLightDebug();
                                            context.getSource().sendSuccess(() -> Component.literal(
                                                    "Lightmap debug toggled " + (enabled ? "ON" : "OFF") + "."), false);
                                            return 1;
                                        }))
                                .executes(context -> {
                                    boolean enabled = RenderPipelineProfiler.getInstance().isLightDebug();
                                    context.getSource().sendSuccess(() -> Component.literal(
                                            "Lightmap debug is currently " + (enabled ? "ON" : "OFF") + "."), false);
                                    return 1;
                                }))));
    }

    private static void sendReportToChat(CommandSourceStack source, String report) {
        String[] lines = report.split("\\n");

        for (String line : lines) {
            if (line.isEmpty()) {
                continue;
            }

            final String message = line;
            source.sendSuccess(() -> Component.literal(message), false);
        }
    }
}
