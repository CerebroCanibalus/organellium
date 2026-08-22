package team.visceral.organellium.impl.commands;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import team.visceral.organellium.impl.benchmark.BenchmarkAutoPilot;
import team.visceral.organellium.impl.cauce.CauceConfig;
import team.visceral.organellium.impl.cauce.CauceOrchestrator;
import team.visceral.organellium.impl.compat.OrganelliumCompat;
import team.visceral.organellium.impl.cauce.gametest.CauceGameTestSession;
import team.visceral.organellium.impl.cauce.metrics.ChunkLifecycleMetrics;
import team.visceral.organellium.impl.cauce.metrics.VertigoMetrics;
import team.visceral.organellium.impl.cauce.scheduler.VertigoConfig;
import team.visceral.organellium.impl.render.indirect.IndirectDrawConfig;
import team.visceral.organellium.impl.render.profiling.RenderPipelineProfiler;
import team.visceral.organellium.impl.render.texture.pipeline.TexturePipelineConfig;
import team.visceral.organellium.impl.render.thinl.ThinGL;
import team.visceral.organellium.impl.render.thinl.ThinGLConfig;
import team.visceral.organellium.impl.render.thinl.ThinGLMetrics;

/**
 * Unified client command dispatcher for Organellium.
 *
 * <p>Consolidates /cauce, /organellium thigl, /organellium profile
 * and new /organellium module runtime toggles.</p>
 *
 * <p>Usage:
 * <ul>
 *   <li>{@code /organellium cauce [status|metrics]}</li>
 *   <li>{@code /organellium cauce gametest [start|stop|report]}</li>
 *   <li>{@code /organellium thigl [status|metrics|reset]}</li>
 *   <li>{@code /organellium thigl metrics [true|false]}</li>
 *   <li>{@code /organellium profile [start|stop|status]}</li>
 *   <li>{@code /organellium profile lightdebug [status]}</li>
 *   <li>{@code /organellium module &lt;name&gt; [enable|disable|status]}</li>
 * </ul>
 *
 * <p>The old {@code /cauce} root command is deprecated but kept for backwards compatibility.
 */
// [DELTA] — Comandos unificados /organellium (cauce|thigl|profile|module).
// Comando raíz que agrupa todos los subcomandos legacy en una sola interfaz;
// los comandos /cauce, /thigl, /profile se mantienen por retrocompatibilidad.
public final class OrganelliumClientCommands {
    private OrganelliumClientCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        var root = Commands.literal("organellium");

        // -- Cauce subcommands --
        root.then(Commands.literal("cauce")
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> buildCauceStatus(), false);
                            return 1;
                        }))
                .then(Commands.literal("metrics")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> ChunkLifecycleMetrics.getInstance().currentReport(), false);
                            return 1;
                        }))
                .then(Commands.literal("gametest")
                        .then(Commands.literal("start")
                                .executes(ctx -> {
                                    CauceGameTestSession.getInstance().start();
                                    ctx.getSource().sendSuccess(() -> Component.literal("Cauce GameTest session started. Check latest.log for per-section latencies."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("stop")
                                .executes(ctx -> {
                                    CauceGameTestSession.getInstance().stop();
                                    ctx.getSource().sendSuccess(() -> Component.literal("Cauce GameTest session stopped. Use /organellium cauce gametest report."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("report")
                                .executes(ctx -> {
                                    String report = CauceGameTestSession.getInstance().buildReport();
                                    ctx.getSource().sendSuccess(() -> Component.literal(report), false);
                                    return 1;
                                })))
                // -- W1 VERTIGO fase 1 (política de Cauce) --
                .then(Commands.literal("vertigo")
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "VERTIGO (prioridad vertical): " + VertigoConfig.report()), false);
                                    return 1;
                                }))
                        .then(Commands.literal("report")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            VertigoMetrics.getInstance().report()), false);
                                    return 1;
                                }))
                        .then(Commands.literal("reset")
                                .executes(ctx -> {
                                    VertigoMetrics.getInstance().reset();
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "VERTIGO metrics reset. Protocolo A/B: off→reset→escenario→report, on→reset→mismo escenario→report."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("on")
                                .executes(ctx -> {
                                    VertigoConfig.setRuntimeDisabled(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal("VERTIGO ACTIVADO — colas de rebuild ordenadas por proximidad vertical."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    VertigoConfig.setRuntimeDisabled(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal("VERTIGO desactivado — orden FIFO de traversal."), false);
                                    return 1;
                                }))));

        // -- Server harness subcommands (F7) --
        root.then(Commands.literal("server")
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            String report = team.visceral.organellium.impl.server.OrganelliumServerHarness.getInstance().report();
                            ctx.getSource().sendSuccess(() -> Component.literal(report), false);
                            return 1;
                        }))
                .then(Commands.literal("reset")
                        .executes(ctx -> {
                            var harness = team.visceral.organellium.impl.server.OrganelliumServerHarness.getInstance();
                            harness.tickProfiler().reset();
                            harness.chunkMetrics().clear();
                            ctx.getSource().sendSuccess(() -> Component.literal("Server harness metrics reset."), false);
                            return 1;
                        })));

        // -- Engine bridge subcommands (plan v3: observación) --
        root.then(Commands.literal("engine")
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            String report = team.visceral.organellium.impl.server.OrganelliumEngineBridge.getInstance().report();
                            ctx.getSource().sendSuccess(() -> Component.literal(report), false);
                            return 1;
                        }))
                .then(Commands.literal("enable")
                        .executes(ctx -> {
                            var bridge = team.visceral.organellium.impl.server.OrganelliumEngineBridge.getInstance();
                            bridge.enable();
                            bridge.startWorkers();
                            ctx.getSource().sendSuccess(() -> Component.literal("Engine bridge enabled (modo observación, plan v3)."), false);
                            return 1;
                        }))
                .then(Commands.literal("disable")
                        .executes(ctx -> {
                            team.visceral.organellium.impl.server.OrganelliumEngineBridge.getInstance().disable();
                            ctx.getSource().sendSuccess(() -> Component.literal("Engine bridge disabled."), false);
                            return 1;
                        })));

        // -- Compatibility subcommands (F7, unificado Cytoplasm) --
        root.then(Commands.literal("compat")
                .executes(ctx -> {
                    ctx.getSource().sendSuccess(() -> Component.literal(OrganelliumCompat.manager().report()), false);
                    return 1;
                })
                .then(Commands.literal("force")
                        .then(Commands.literal("on")
                                .executes(ctx -> {
                                    OrganelliumCompat.setForceOverride(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal("Compatibility force mode ON (risk accepted). Modules will not auto-disable."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    OrganelliumCompat.setForceOverride(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal("Compatibility force mode OFF."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal("Compatibility force mode: " + (OrganelliumCompat.isForceOverride() ? "ON" : "off")), false);
                                    return 1;
                                }))));

        // -- ThinGL subcommands --
        root.then(Commands.literal("thigl")
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(buildThinGLStatus()), false);
                            return 1;
                        }))
                .then(Commands.literal("metrics")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(buildThinGLMetrics()), false);
                            return 1;
                        })
                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                .executes(ctx -> {
                                    boolean enabled = BoolArgumentType.getBool(ctx, "enabled");
                                    ThinGLConfig.setMetricsEnabled(enabled);
                                    if (enabled) ThinGL.getInstance().metrics().reset();
                                    ctx.getSource().sendSuccess(() -> Component.literal("ThinGL metrics " + (enabled ? "enabled" : "disabled") + "."), false);
                                    return 1;
                                })))
                .then(Commands.literal("reset")
                        .executes(ctx -> {
                            ThinGL.getInstance().metrics().reset();
                            ctx.getSource().sendSuccess(() -> Component.literal("ThinGL metrics reset."), false);
                            return 1;
                        })));

        // -- Profile subcommands --
        root.then(Commands.literal("profile")
                .then(Commands.literal("start")
                        .executes(ctx -> {
                            RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
                            if (profiler.isManualMode()) {
                                ctx.getSource().sendFailure(Component.literal("Profiling is already running. Use /organellium profile stop first."));
                                return 0;
                            }
                            profiler.startProfiling();
                            ctx.getSource().sendSuccess(() -> Component.literal("Render profiling started. Move around, then run /organellium profile stop."), false);
                            return 1;
                        }))
                .then(Commands.literal("stop")
                        .executes(ctx -> {
                            RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
                            if (!profiler.isManualMode()) {
                                ctx.getSource().sendFailure(Component.literal("Profiling is not running. Use /organellium profile start first."));
                                return 0;
                            }
                            String report = profiler.stopProfiling();
                            if (report == null) {
                                ctx.getSource().sendFailure(Component.literal("Failed to stop profiling."));
                                return 0;
                            }
                            sendReportToChat(ctx.getSource(), report);
                            return 1;
                        }))
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            RenderPipelineProfiler profiler = RenderPipelineProfiler.getInstance();
                            if (profiler.isManualMode()) {
                                ctx.getSource().sendSuccess(() -> Component.literal("Profiling running: " + profiler.getFrameCount() + " frames captured so far."), false);
                            } else {
                                ctx.getSource().sendSuccess(() -> Component.literal("Profiling idle. Use /organellium profile start to capture."), false);
                            }
                            return 1;
                        }))
                .then(Commands.literal("lightdebug")
                        .executes(ctx -> {
                            boolean enabled = RenderPipelineProfiler.getInstance().toggleLightDebug();
                            ctx.getSource().sendSuccess(() -> Component.literal("Lightmap debug " + (enabled ? "ON" : "OFF") + "."), false);
                            return 1;
                        })
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    boolean enabled = RenderPipelineProfiler.getInstance().isLightDebug();
                                    ctx.getSource().sendSuccess(() -> Component.literal("Lightmap debug is currently " + (enabled ? "ON" : "OFF") + "."), false);
                                    return 1;
                                }))))
                .then(Commands.literal("mixins")
                        .then(Commands.literal("start")
                                .executes(ctx -> {
                                    team.visceral.organellium.impl.render.profiling.OrganelliumMixinProfiler profiler =
                                            team.visceral.organellium.impl.render.profiling.OrganelliumMixinProfiler.getInstance();
                                    profiler.reset();
                                    profiler.start();
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "Mixin runtime attribution started (sampling render thread every 50ms). Run /organellium profile mixins stop to see the report."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("stop")
                                .executes(ctx -> {
                                    team.visceral.organellium.impl.render.profiling.OrganelliumMixinProfiler profiler =
                                            team.visceral.organellium.impl.render.profiling.OrganelliumMixinProfiler.getInstance();
                                    String report = profiler.stop();
                                    sendReportToChat(ctx.getSource(), report);
                                    return 1;
                                }))
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    String status = team.visceral.organellium.impl.render.profiling.OrganelliumMixinProfiler.getInstance().status();
                                    ctx.getSource().sendSuccess(() -> Component.literal(status), false);
                                    return 1;
                                })));

        // -- Module runtime toggles --
        root.then(Commands.literal("module")
                .then(Commands.literal("indirect_draw")
                        .then(Commands.literal("enable")
                                .executes(ctx -> {
                                    IndirectDrawConfig.setRuntimeEnabled(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal("Indirect draw ENABLED (next render pass)."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("disable")
                                .executes(ctx -> {
                                    IndirectDrawConfig.setRuntimeEnabled(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal("Indirect draw DISABLED (falling back to legacy)."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal("Indirect draw: available=" + IndirectDrawConfig.isAvailable() + " enabled=" + IndirectDrawConfig.enabled()), false);
                                    return 1;
                                })))
                .then(Commands.literal("cauce")
                        .then(Commands.literal("enable")
                                .executes(ctx -> {
                                    CauceConfig.setRuntimeDisabled(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal("Cauce ENABLED."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("disable")
                                .executes(ctx -> {
                                    CauceConfig.setRuntimeDisabled(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal("Cauce DISABLED."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    var compat = OrganelliumCompat.manager();
                                    boolean prop = Boolean.getBoolean("organellium.cauce.enabled");
                                    boolean rt = CauceConfig.isRuntimeDisabled();
                                    boolean active = CauceOrchestrator.getInstance() != null;
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "Cauce: property=" + prop + " disabled=" + rt + " active=" + active + " compat=" + (compat.scan().isEmpty() ? "ok" : "issues")), false);
                                    return 1;
                                })))
                .then(Commands.literal("thigl")
                        .then(Commands.literal("enable")
                                .executes(ctx -> {
                                    ThinGLConfig.setEnabled(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal("ThinGL ENABLED."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("disable")
                                .executes(ctx -> {
                                    ThinGLConfig.setEnabled(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal("ThinGL DISABLED."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "ThinGL: enabled=" + ThinGLConfig.enabled() + " metrics=" + ThinGLConfig.metrics()), false);
                                    return 1;
                                })))
                .then(Commands.literal("texture_pipeline")
                        .then(Commands.literal("enable")
                                .executes(ctx -> {
                                    TexturePipelineConfig.setRuntimeDisabled(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal("Texture pipeline ENABLED (GPU mipmaps + anisotropic)."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("disable")
                                .executes(ctx -> {
                                    TexturePipelineConfig.setRuntimeDisabled(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal("Texture pipeline DISABLED (falling back to CPU mipmaps)."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "Texture pipeline: available=" + TexturePipelineConfig.isAvailable()
                                                    + " enabled=" + TexturePipelineConfig.enabled()
                                                    + " anisotropic=" + TexturePipelineConfig.anisotropicLevel() + "x"), false);
                                    return 1;
                                }))));

        // -- Benchmark subcommands (harness A/B, Fase 1) --
        root.then(Commands.literal("bench")
                .then(Commands.literal("start")
                        .then(Commands.argument("dir", StringArgumentType.word())
                                .then(Commands.argument("dur", DoubleArgumentType.doubleArg())
                                        .executes(ctx -> {
                                            String dir = StringArgumentType.getString(ctx, "dir");
                                            double dur = DoubleArgumentType.getDouble(ctx, "dur");
                                            BenchmarkAutoPilot b = BenchmarkAutoPilot.getInstance();
                                            if (b.isRunning()) {
                                                ctx.getSource().sendFailure(Component.literal("Benchmark already running. Use /organellium bench stop first."));
                                                return 0;
                                            }
                                            try {
                                                b.start(dir, dur);
                                                ctx.getSource().sendSuccess(() -> Component.literal("Benchmark started: dir=" + dir + " dur=" + dur + "s. Log: run/benchmarks/bench_*.csv"), false);
                                                return 1;
                                            } catch (IllegalArgumentException e) {
                                                ctx.getSource().sendFailure(Component.literal(e.getMessage()));
                                                return 0;
                                            }
                                        }))))
                .then(Commands.literal("stop")
                        .executes(ctx -> {
                            BenchmarkAutoPilot b = BenchmarkAutoPilot.getInstance();
                            if (!b.isRunning()) {
                                ctx.getSource().sendFailure(Component.literal("Benchmark is not running."));
                                return 0;
                            }
                            b.stop();
                            ctx.getSource().sendSuccess(() -> Component.literal("Benchmark stopped. Log: " + b.getOutputFile()), false);
                            return 1;
                        }))
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            BenchmarkAutoPilot b = BenchmarkAutoPilot.getInstance();
                            ctx.getSource().sendSuccess(() -> Component.literal("Benchmark " + (b.isRunning() ? "RUNNING" : "idle")), false);
                            return 1;
                        })));

        dispatcher.register(root);
    }

    // ---- helpers ----

    private static Component buildCauceStatus() {
        var compatibility = OrganelliumCompat.manager();
        boolean propertyEnabled = Boolean.getBoolean("organellium.cauce.enabled");
        boolean runtimeDisabled = CauceConfig.isRuntimeDisabled();
        boolean forced = compatibility.isForced();
        boolean active = CauceOrchestrator.getInstance() != null;

        var b = new StringBuilder();
        b.append("Cauce Chunk Renderer status:\n");
        b.append("  Enabled by property: ").append(propertyEnabled).append('\n');
        b.append("  Runtime disabled: ").append(runtimeDisabled).append('\n');
        b.append("  Force override: ").append(forced).append('\n');
        b.append("  Active: ").append(active).append('\n');

        var issues = compatibility.scan();
        if (issues.isEmpty()) {
            b.append("  Compatibility: no known conflicts");
        } else {
            b.append("  Compatibility issues (").append(issues.size()).append("):\n");
            for (var issue : issues) {
                b.append("    [").append(issue.level().displayName()).append("] ")
                        .append(issue.modId()).append(": ").append(issue.message()).append('\n');
            }
        }

        return Component.literal(b.toString().trim());
    }

    private static String buildThinGLStatus() {
        var b = new StringBuilder();
        b.append("ThinGL status:\n");
        b.append("  Enabled: ").append(ThinGLConfig.enabled()).append('\n');
        b.append("  Metrics: ").append(ThinGLConfig.metrics()).append('\n');
        b.append("  Max texture units: ").append(ThinGLConfig.maxTextureUnits()).append('\n');
        b.append("  Tracker class: ").append(ThinGL.getInstance().tracker().getClass().getSimpleName());
        return b.toString().trim();
    }

    private static String buildThinGLMetrics() {
        ThinGLMetrics metrics = ThinGL.getInstance().metrics();
        var b = new StringBuilder();
        b.append("ThinGL metrics (last reset → now)\n");
        b.append("  Enabled: ").append(ThinGLConfig.enabled()).append('\n');
        b.append("  Metrics collection: ").append(ThinGLConfig.metrics()).append('\n');
        b.append("  Total state calls: ").append(metrics.issuedCalls() + metrics.redundantCalls()).append('\n');
        b.append("  Issued: ").append(metrics.issuedCalls()).append('\n');
        b.append("  Redundant: ").append(metrics.redundantCalls()).append('\n');
        b.append(String.format("  Saved ratio: %.2f%%\n", metrics.savedRatio() * 100.0));
        b.append("  By category:\n");
        for (ThinGLMetrics.Category cat : ThinGLMetrics.Category.values()) {
            long issued = metrics.issuedCalls(cat);
            long redundant = metrics.redundantCalls(cat);
            long total = issued + redundant;
            double ratio = total == 0 ? 0.0 : (double) redundant / total;
            b.append(String.format("    %-12s total=%6d issued=%6d redundant=%6d saved=%5.1f%%\n",
                    cat.name().toLowerCase(), total, issued, redundant, ratio * 100.0));
        }
        return b.toString().trim();
    }

    private static void sendReportToChat(CommandSourceStack source, String report) {
        for (String line : report.split("\n")) {
            if (line.isEmpty()) continue;
            source.sendSuccess(() -> Component.literal(line), false);
        }
    }
}
