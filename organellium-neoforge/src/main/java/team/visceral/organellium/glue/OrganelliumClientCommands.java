// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.glue;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import team.visceral.organellium.render.bridge.cauce.CauceConfig;
import team.visceral.organellium.render.bridge.cauce.CauceOrchestrator;
import team.visceral.organellium.compat.OrganelliumCompat;
import team.visceral.organellium.render.bridge.cauce.CauceGameTestSession;
import team.visceral.organellium.render.bridge.cauce.metrics.ChunkLifecycleMetrics;
import team.visceral.organellium.render.bridge.cauce.metrics.VertigoMetrics;
import team.visceral.organellium.render.bridge.cauce.scheduler.VertigoConfig;
import team.visceral.organellium.render.chunk.compile.executor.PresupuestoMallas;
import team.visceral.organellium.render.indirect.IndirectDrawConfig;
import team.visceral.organellium.render.lighting.OrganelliumField;
import team.visceral.organellium.memoria.MedidorMemoria;
import team.visceral.organellium.render.profiling.RenderPipelineProfiler;
import team.visceral.organellium.render.texture.TexturePipelineConfig;
import team.visceral.cytoplasm.scheduler.concurrent.CheckedThreadLocalRandom;

/**
 * Unified client command dispatcher for Organellium.
 *
 * <p>Consolidates /cauce, /organellium profile
 * and new /organellium module runtime toggles.</p>
 *
 * <p>Usage:
 * <ul>
 *   <li>{@code /organellium cauce [status|metrics]}</li>
 *   <li>{@code /organellium cauce gametest [start|stop|report]}</li>
 *   <li>{@code /organellium profile [start|stop|status]}</li>
 *   <li>{@code /organellium profile lightdebug [status]}</li>
 *   <li>{@code /organellium module &lt;name&gt; [enable|disable|status]}</li>
 *   <li>{@code /organellium threadcheck [status|on|off]} - FASE 2.0</li>
 * </ul>
 *
 * <p>The old {@code /cauce} root command is deprecated but kept for backwards compatibility.
 */
// Comando raÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Â­z que agrupa todos los subcomandos legacy en una sola interfaz;
// los comandos /cauce, /profile se mantienen por retrocompatibilidad.
public final class OrganelliumClientCommands {
    private OrganelliumClientCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        var root = Commands.literal("organellium");

        // [DELTA] 2026-10-19: captura manual. `/organellium shot [nombre]` escribe en
        // <padre>/screenshots/ (el padre lo fija el harness por request o el -Dorganellium.shot.dir).
        // Sirve para el trabajo VISUAL: mirar el antes/despues de Q-1, color de luz, etc.
        root.then(Commands.literal("shot")
                .executes(ctx -> {
                    ScreenshotCapture.grab(null);
                    ctx.getSource().sendSuccess(() -> Component.literal(
                            "[Shot] " + ScreenshotCapture.resolve(null).getAbsolutePath()), false);
                    return 1;
                })
                .then(Commands.argument("name", com.mojang.brigadier.arguments.StringArgumentType.word())
                        .executes(ctx -> {
                            String name = com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "name");
                            ScreenshotCapture.grab(name);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[Shot] " + ScreenshotCapture.resolve(name).getAbsolutePath()), false);
                            return 1;
                        })));

        // [DELTA] MEMORIA (2026-12-10): EL INFORME DE RAM AHORA, por tipos y por dueno. Es el mismo
        // medidor que publica la linea periodica `[ram]`, pero completo: cada pool del JVM, cada
        // buffer, la VRAM, la RSS, cada sumidero y la tasa de cada hilo. (o_-)
        root.then(Commands.literal("memoria")
                .executes(ctx -> {
                    for (String l : MedidorMemoria.informe()) {
                        ctx.getSource().sendSuccess(() -> Component.literal(l), false);
                    }
                    return 1;
                }));

        // [DELTA] MEMORIA (2026-12-12): EL TECHO DE MALLAS EN COLA, MALEABLE EN RUNTIME.
        // Sin argumento lo dice; `auto` vuelve al controlador adaptativo; `N` lo clava en N MB.
        root.then(Commands.literal("chunks")
                .executes(ctx -> {
                    ctx.getSource().sendSuccess(
                            () -> Component.literal("[chunks] " + PresupuestoMallas.resumen()), false);
                    return 1;
                })
                .then(Commands.literal("auto")
                        .executes(ctx -> {
                            PresupuestoMallas.auto();
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[chunks] automatico: " + PresupuestoMallas.resumen()), false);
                            return 1;
                        }))
                .then(Commands.argument("mb", IntegerArgumentType.integer(16, 128))
                        .executes(ctx -> {
                            int mb = IntegerArgumentType.getInteger(ctx, "mb");
                            // 1 MB = 8 chunks con la estimacion de 128 KB (la verdad es una sola).
                            PresupuestoMallas.fijar(mb * 8);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[chunks] clavado: " + PresupuestoMallas.resumen()), false);
                            return 1;
                        })));

        // [DELTA] LUMINA 2.0 P6-quater (2026-11-18): **EL INTERRUPTOR EN CALIENTE DE LA GI.**
        //
        // POR QUE EXISTE (landmine 138): la GI es un efecto de menos del 10 % y entre dos SESIONES no
        // es atribuible -el estado del horneado pesa lo mismo que el efecto (medido: +26 % de luma y
        // una pared de oliva a gris que no era GI)-. Con esto, el MISMO cliente enciende y apaga en la
        // MISMA sesion: dos fotos, el mismo mundo, el mismo horneado, y la diferencia es la GI.
        //
        // Y es un comando de CLIENTE (`RegisterClientCommandsEvent`), asi que el arnes lo puede mandar
        // por `-Cmds`: NeoForge lo intercepta en `ClientPacketListener.sendCommand` antes de firmarlo.
        root.then(Commands.literal("lumina")
                .then(Commands.literal("gi")
                        .then(Commands.literal("on")
                                .executes(ctx -> {
                                    OrganelliumField.setBounce(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[LUMINA] GI ON (en caliente; sale de la proxima "
                                                    + "recomposicion del composito)"), false);
                                    return 1;
                                }))
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    OrganelliumField.setBounce(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[LUMINA] GI OFF (en caliente; el composito se recompone "
                                                    + "sin ella en el proximo frame)"), false);
                                    return 1;
                                })))
                .then(Commands.literal("salto")
                        .then(Commands.literal("on")
                                .executes(ctx -> {
                                    OrganelliumField.setSalto(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[LUMINA] salto de 4 bloques ON"), false);
                                    return 1;
                                }))
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    OrganelliumField.setSalto(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[LUMINA] salto de 4 bloques OFF (solo la difusion de "
                                                    + "1 bloque: el camino de P6-bis)"), false);
                                    return 1;
                                })))
                .then(Commands.literal("escala")
                        .then(Commands.argument("pct", IntegerArgumentType.integer(0, 255))
                                .executes(ctx -> {
                                    int pct = IntegerArgumentType.getInteger(ctx, "pct");
                                    OrganelliumField.setEscala(pct);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[LUMINA] escala de la GI = " + pct + " % (en caliente; "
                                                    + "el equilibrio fisico es 100)"), false);
                                    return 1;
                                })))
                // [DELTA] (2026-11-19, T2-A2) **LA SONDA DE UN BLOQUE FIJO: EL INSTRUMENTO DE G3.**
                //
                // G3 pide "sonda anclada a un bloque fijo, max abs(dLuma/dframe) = 0 con la camara
                // moviendose". Una foto no puede medirlo (congela un frame) y el valor de un vertice
                // cambia con la camara: lo que se mide es el CAMPO en un bloque del MUNDO, leido de
                // la GPU cada N frames. La serie sale sola en el log (`[sonda fija]`), tres o cuatro
                // numeros por linea, para que el parser no dependa de un orden largo (landmine 151).
                .then(Commands.literal("sonda")
                        // [DELTA] S5-V5 (2026-11-23): sin argumentos = el bloque donde estas. Pedirle
                        // las coordenadas al jugador para una sonda es la forma de que la sonda no
                        // se use, y sin sonda "no hay color" admite cinco culpables distintos. (o_-)
                        .executes(ctx -> {
                            var p = net.minecraft.client.Minecraft.getInstance().player;
                            if (p == null) {
                                ctx.getSource().sendFailure(Component.literal("[Luz] sin jugador"));
                                return 0;
                            }
                            var b = p.blockPosition();
                            String r = OrganelliumField.encenderSondaFija(b.getX(), b.getY(), b.getZ(), 20);
                            ctx.getSource().sendSuccess(() -> Component.literal("[Luz] " + r), false);
                            return 1;
                        })
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    String r = OrganelliumField.apagarSondaFija();
                                    ctx.getSource().sendSuccess(() -> Component.literal("[Luz] " + r),
                                            false);
                                    return 1;
                                }))
                        .then(Commands.literal("leer")
                                .executes(ctx -> {
                                    String r = OrganelliumField.sondaFijaResumen();
                                    ctx.getSource().sendSuccess(() -> Component.literal("[Luz] " + r),
                                            false);
                                    return 1;
                                }))
                        .then(Commands.argument("x", IntegerArgumentType.integer())
                                .then(Commands.argument("y", IntegerArgumentType.integer())
                                        .then(Commands.argument("z", IntegerArgumentType.integer())
                                                .executes(ctx -> {
                                                    int x = IntegerArgumentType.getInteger(ctx, "x");
                                                    int y = IntegerArgumentType.getInteger(ctx, "y");
                                                    int z = IntegerArgumentType.getInteger(ctx, "z");
                                                    String r = OrganelliumField
                                                            .encenderSondaFija(x, y, z, 20);
                                                    ctx.getSource().sendSuccess(
                                                            () -> Component.literal("[Luz] " + r), false);
                                                    return 1;
                                                })
                                                // [DELTA] S5-V37 (2026-11-24): **LA CADENCIA ES UN
                                                // ARGUMENTO.** El banco de estres mide series CORTAS (una
                                                // escena de < 60 s): con los 20 frames fijos, 6 puntos de
                                                // sonda costaban 360 frames = 12 s, mas que las cuatro
                                                // fotos. Con 6 frames, tres lecturas caben en 18. El valor
                                                // EFECTIVO sigue saliendo en la respuesta, que es lo que
                                                // pide el landmine 131 (sin el, "no hay color" y "la sonda
                                                // no corre" son la misma foto). (o_-)
                                                .then(Commands.argument("cadencia",
                                                                IntegerArgumentType.integer(1, 240))
                                                        .executes(ctx -> {
                                                            int x = IntegerArgumentType.getInteger(ctx, "x");
                                                            int y = IntegerArgumentType.getInteger(ctx, "y");
                                                            int z = IntegerArgumentType.getInteger(ctx, "z");
                                                            int cad = IntegerArgumentType
                                                                    .getInteger(ctx, "cadencia");
                                                            String r = OrganelliumField
                                                                    .encenderSondaFija(x, y, z, cad);
                                                            ctx.getSource().sendSuccess(
                                                                    () -> Component.literal("[Luz] " + r),
                                                                    false);
                                                            return 1;
                                                        }))))))
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            var b = new StringBuilder();
                            b.append("[LUMINA] gi=").append(OrganelliumField.GI_ENABLED ? "on" : "off");
                            b.append(" escala=").append(OrganelliumField.GI_ESCALA_PCT).append("%");
                            b.append(" salto=")
                                    .append(OrganelliumField.SALTO_ENABLED ? "4b" : "off");
                            b.append(" K=").append(team.visceral.organellium.render.lighting.PaseLuz
                                    .REBOTE_FINO_K).append("/255");
                            ctx.getSource().sendSuccess(() -> Component.literal(b.toString()), false);
                            return 1;
                        })));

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
                // -- W1 VERTIGO fase 1 (polÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Â­tica de Cauce) --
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
                                            "VERTIGO metrics reset. Protocolo A/B: offÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â ÃƒÂ¢Ã¢â€šÂ¬Ã¢â€žÂ¢resetÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â ÃƒÂ¢Ã¢â€šÂ¬Ã¢â€žÂ¢escenarioÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â ÃƒÂ¢Ã¢â€šÂ¬Ã¢â€žÂ¢report, onÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â ÃƒÂ¢Ã¢â€šÂ¬Ã¢â€žÂ¢resetÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â ÃƒÂ¢Ã¢â€šÂ¬Ã¢â€žÂ¢mismo escenarioÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â ÃƒÂ¢Ã¢â€šÂ¬Ã¢â€žÂ¢report."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("on")
                                .executes(ctx -> {
                                    VertigoConfig.setRuntimeDisabled(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal("VERTIGO ACTIVADO ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â colas de rebuild ordenadas por proximidad vertical."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    VertigoConfig.setRuntimeDisabled(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal("VERTIGO desactivado ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â orden FIFO de traversal."), false);
                                    return 1;
                                }))));

        // -- Server harness subcommands (F7) --
        root.then(Commands.literal("server")
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            String report = team.visceral.organellium.worldgen.OrganelliumServerHarness.getInstance().report();
                            ctx.getSource().sendSuccess(() -> Component.literal(report), false);
                            return 1;
                        }))
                .then(Commands.literal("reset")
                        .executes(ctx -> {
                            var harness = team.visceral.organellium.worldgen.OrganelliumServerHarness.getInstance();
                            harness.tickProfiler().reset();
                            harness.chunkMetrics().clear();
                            ctx.getSource().sendSuccess(() -> Component.literal("Server harness metrics reset."), false);
                            return 1;
                        })));

        // -- Engine bridge subcommands (plan v3: observaciÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Â³n) --
        root.then(Commands.literal("engine")
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            String report = team.visceral.organellium.worldgen.OrganelliumEngineBridge.getInstance().report();
                            ctx.getSource().sendSuccess(() -> Component.literal(report), false);
                            return 1;
                        }))
                .then(Commands.literal("enable")
                        .executes(ctx -> {
                            var bridge = team.visceral.organellium.worldgen.OrganelliumEngineBridge.getInstance();
                            bridge.enable();
                            bridge.startWorkers();
                            ctx.getSource().sendSuccess(() -> Component.literal("Engine bridge enabled (modo observaciÃƒÆ’Ã†â€™Ãƒâ€šÃ‚Â³n, plan v3)."), false);
                            return 1;
                        }))
                .then(Commands.literal("disable")
                        .executes(ctx -> {
                            team.visceral.organellium.worldgen.OrganelliumEngineBridge.getInstance().disable();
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
                                    team.visceral.organellium.render.profiling.OrganelliumMixinProfiler profiler =
                                            team.visceral.organellium.render.profiling.OrganelliumMixinProfiler.getInstance();
                                    profiler.reset();
                                    profiler.start();
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "Mixin runtime attribution started (sampling render thread every 50ms). Run /organellium profile mixins stop to see the report."), false);
                                    return 1;
                                }))
                        .then(Commands.literal("stop")
                                .executes(ctx -> {
                                    team.visceral.organellium.render.profiling.OrganelliumMixinProfiler profiler =
                                            team.visceral.organellium.render.profiling.OrganelliumMixinProfiler.getInstance();
                                    String report = profiler.stop();
                                    sendReportToChat(ctx.getSource(), report);
                                    return 1;
                                }))
                        .then(Commands.literal("status")
                                .executes(ctx -> {
                                    String status = team.visceral.organellium.render.profiling.OrganelliumMixinProfiler.getInstance().status();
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

        // -- FASE 2.0: Thread-safety net toggles --
        // CheckedThreadLocalRandom is the Cytoplasm FASE 2.0 primitive that
        // detects thread-unsafe random access (e.g. vanilla ThreadLocalRandom
        // being touched from a worker that doesn't own the per-chunk random
        // state). Default OFF in production. Enable with /organellium
        // threadcheck on to surface violations before they corrupt terrain.
        root.then(Commands.literal("threadcheck")
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            CheckedThreadLocalRandom c = CheckedThreadLocalRandom.getInstance();
                            ctx.getSource().sendSuccess(() -> Component.literal(c.report()), false);
                            return 1;
                        }))
                .then(Commands.literal("on")
                        .executes(ctx -> {
                            CheckedThreadLocalRandom.getInstance().enable();
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "Cytoplasm thread-check enabled (FASE 2.0). " +
                                    "Vanilla ThreadLocalRandom access from non-worldgen threads will AssertionError."), false);
                            return 1;
                        }))
                .then(Commands.literal("off")
                        .executes(ctx -> {
                            CheckedThreadLocalRandom.getInstance().disable();
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "Cytoplasm thread-check disabled. Vanilla output unaffected."), false);
                            return 1;
                        })));

        // -- FASE 2.2.X: GPU routing toggle --
        // PhaseRouter records every chunk phase upgrade request in
        // ChunkPhaseRegistry.markSeen (telemetry). When cyt.gpuRouting is
        // enabled, the router also submits the work to the Cytoplasm
        // AsyncScheduler in parallel with vanilla so a future FASE 2.3+ can
        // turn Cytoplasm into the upgrader of record without changing the
        // mixin again. Vanilla execution is never altered.
        root.then(Commands.literal("phase_router")
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            String r = team.visceral.organellium.worldgen.PhaseRouter.getInstance().report();
                            String registry = team.visceral.cytoplasm.engine.bridge.ChunkPhaseRegistry.getInstance().report();
                            ctx.getSource().sendSuccess(() -> Component.literal("PhaseRouter: " + r), false);
                            ctx.getSource().sendSuccess(() -> Component.literal("Registry: " + registry), false);
                            return 1;
                        }))
                .then(Commands.literal("on")
                        .executes(ctx -> {
                            team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(true);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "Cytoplasm GPU routing ENABLED (FASE 2.2.X). Vanilla execution still source-of-truth; " +
                                    "BIOMES+NOISE tasks raced in parallel. Default OFF."), false);
                            return 1;
                        }))
                .then(Commands.literal("off")
                        .executes(ctx -> {
                            team.visceral.organellium.worldgen.EngineConfig.setRuntimeGpuRouting(false);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "Cytoplasm GPU routing DISABLED. Vanilla is sole worldgen driver (Cytoplasm observation only)."), false);
                            return 1;
                        })));

        // -- FASE 2.9.C: player-priority dispatch toggle --
        // Ordena el dispatch scheduler-driven por cercania al jugador mas cercano
        // (o al origen si no hay jugadores). El pool de worldgen es FIFO, asi que
        // el orden de submit define que chunks reciben un worker primero.
        root.then(Commands.literal("chunk_priority")
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            String r = team.visceral.organellium.worldgen.OrganelliumChunkTaskDriver
                                    .getInstance().report();
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "Player-priority dispatch: " + r), false);
                            return 1;
                        }))
                .then(Commands.literal("on")
                        .executes(ctx -> {
                            team.visceral.organellium.worldgen.EngineConfig.setRuntimePlayerPriority(true);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "Player-priority dispatch ENABLED (FASE 2.9.C). Nearest-player chunks get a worldgen worker first."), false);
                            return 1;
                        }))
                .then(Commands.literal("off")
                        .executes(ctx -> {
                            team.visceral.organellium.worldgen.EngineConfig.setRuntimePlayerPriority(false);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "Player-priority dispatch DISABLED (FIFO claim order)."), false);
                            return 1;
                        })));

        // -- FASE D: pregen de vista distante (hasta 128 chunks, cap vanilla 32) --
        // Benchmark de THROUGHPUT: fuerza la generacion de un cuadrado Chebyshev de
        // chunks via FORCED tickets (nivel 33 = FULL, sin ticking) y reporta chunks/seg.
        // Reemplaza los modos flight/teleport del autopilot (2026-09-19).
        root.then(Commands.literal("pregen")
                .then(Commands.argument("radius", IntegerArgumentType.integer(1, 128))
                        .executes(ctx -> startPregen(ctx.getSource(),
                                IntegerArgumentType.getInteger(ctx, "radius"))))
                .then(Commands.literal("stop")
                        .executes(ctx -> {
                            net.minecraft.server.MinecraftServer server =
                                    net.minecraft.client.Minecraft.getInstance().getSingleplayerServer();
                            if (server == null) {
                                ctx.getSource().sendFailure(Component.literal(
                                        "Pregen requiere single-player (servidor integrado)."));
                                return 0;
                            }
                            server.execute(() -> {
                                team.visceral.organellium.worldgen.OrganelliumPregenDriver
                                        .getInstance().stop();
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        "Pregen detenido (tickets liberados)."), false);
                            });
                            return 1;
                        }))
                .then(Commands.literal("status")
                        .executes(ctx -> {
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    team.visceral.organellium.worldgen.OrganelliumPregenDriver
                                            .getInstance().report()), false);
                            return 1;
                        })));

        // -- Luz (campo de irradiancia): el interruptor del modo debug EN VIVO --
        // POR QUE UN COMANDO Y NO UN -D: el General prueba en JUEGO NORMAL. Con el flag de arranque
        // habia que relanzar el juego entero por cada prueba, y eso es exactamente lo que hace que
        // un instrumento no se use. Ademas el debug ahora pinte el valor que APLICA la luz (el del
        // vertex), no el que releia el fragment: ver docs/plans/luz-analisis-2026-10-19.md.
        root.then(Commands.literal("light")
                .then(Commands.literal("debug")
                        .then(Commands.literal("on")
                                .executes(ctx -> {
                                    team.visceral.organellium.render.lighting.OrganelliumField
                                            .setDebug(true);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[Luz] modo debug del campo: ON (se ve el valor CRUDO que "
                                                    + "aplica la luz)"), false);
                                    return 1;
                                }))
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    team.visceral.organellium.render.lighting.OrganelliumField
                                            .setDebug(false);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[Luz] modo debug del campo: OFF"), false);
                                    return 1;
                                })))
                // [DELTA] (2026-11-19) EL TINTE DEL CRISTAL, EN CALIENTE.
                //
                // POR QUE UN COMANDO: el A/B se hacia con DOS ARRANQUES y el primero salia siempre
                // mas oscuro (mundo recien creado, campo a medio hornear) => el "efecto" que se media
                // era el orden de las corridas, no el tinte. Con esto las dos fotos se sacan de la
                // MISMA sesion, con el mismo mundo caliente, y el A/B dura segundos en vez de dos
                // minutos. Es lo que pide la landmine 138 para efectos finos. (o_-)
                //
                // NO basta con cambiar el flag: el color viaja en el alfa del albedo y el campo esta
                // horneado, asi que se tira lo mismo que un cambio de mundo (`refrescar`).
                .then(Commands.literal("tinte")
                        .then(Commands.literal("on")
                                .executes(ctx -> {
                                    team.visceral.organellium.render.lighting.VoxelOccupancy
                                            .setTinte(true);
                                    team.visceral.organellium.render.lighting.ReseteoNivel
                                            .refrescar("tinte=on");
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[Luz] tinte del cristal: ON (el campo se rehornea)"),
                                            false);
                                    return 1;
                                }))
                        .then(Commands.literal("off")
                                .executes(ctx -> {
                                    team.visceral.organellium.render.lighting.VoxelOccupancy
                                            .setTinte(false);
                                    team.visceral.organellium.render.lighting.ReseteoNivel
                                            .refrescar("tinte=off");
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[Luz] tinte del cristal: OFF (el campo se rehornea)"),
                                            false);
                                    return 1;
                                })))
                // [DELTA] (2026-11-19, T3-l): LA SONDA DEL ALBEDO EN LA GPU. El array de host
                // tiene las celdas tintadas y el campo sigue gris: esta lectura dice si el dato
                // llego a la IMAGEN. Se paga 2 frames despues (no bloquea el frame del comando).
                .then(Commands.literal("albedo")
                        .executes(ctx -> {
                            team.visceral.organellium.render.lighting.OrganelliumField
                                    .pedirSondaAlbedo();
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[Luz] sonda del albedo pedida (se lee en 2 frames)"), false);
                            return 1;
                        })
                        .then(Commands.literal("campo")
                                .executes(ctx -> {
                                    team.visceral.organellium.render.lighting.OrganelliumField
                                            .pedirSondaCampo();
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[Luz] sonda del CAMPO pedida (2 frames)"), false);
                                    return 1;
                                }))
                        .then(Commands.literal("leer")
                                .executes(ctx -> {
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[Luz] " + team.visceral.organellium.render.lighting
                                                    .OrganelliumField.albedoProbeResumen()), false);
                                    return 1;
                                })))
                .then(Commands.literal("info")
                        .executes(ctx -> {
                            String s = team.visceral.organellium.render.lighting.OrganelliumField
                                    .stats();
                            ctx.getSource().sendSuccess(() -> Component.literal(s), false);
                            return 1;
                        }))
                // [DELTA] P7 (2026-10-20): LA CONSULTA DE LA GRILLA DE SOLIDEZ (el instrumento del
                // bug "la luz atraviesa los muros que construyo yo").
                //
                // QUE DICE: en un punto dado, (a) que bloque hay, (b) si el bloque OCLUYE (la regla
                // de la grilla: `canOcclude`), (c) que dice la GRILLA (la que lee el shader) y
                // (d) que dice el mundo (la verdad). Si (c) != (d) => la grilla esta vieja: eso es
                // "la luz no se actualiza" (y por eso la luz atraviesa lo recien construido).
                .then(Commands.literal("solid")
                        .executes(ctx -> solidInfo(ctx.getSource())))
                // ESCENA DE PRUEBA, en juego normal: una sala 15x15 con un muro que la divide,
                // una antorcha en un lado y un pilar. El otro lado tiene que quedar OSCURO.
                // Todo va dentro del chunk del jugador (un `fill` que toca un chunk sin cargar
                // falla entero) y de noche (de dia el campo se recorta con el cielo).
                .then(Commands.literal("scene")
                        .executes(ctx -> {
                            var mc = net.minecraft.client.Minecraft.getInstance();
                            var pl = mc.player;
                            if (pl == null || pl.connection == null) {
                                ctx.getSource().sendSuccess(() -> Component.literal(
                                        "[Luz] no hay jugador"), false);
                                return 0;
                            }
                            int x = (int) Math.floor(pl.getX());
                            int y = (int) Math.floor(pl.getY());
                            int z = (int) Math.floor(pl.getZ());
                            String[] cmds = {
                                "fill " + (x - 7) + " " + (y - 1) + " " + (z - 7) + " " + (x + 7) + " "
                                        + (y - 1) + " " + (z + 7) + " stone",
                                "fill " + (x - 7) + " " + y + " " + (z - 7) + " " + (x + 7) + " " + (y + 8)
                                        + " " + (z + 7) + " air",
                                "fill " + (x + 8) + " " + (y - 1) + " " + (z - 7) + " " + (x + 8) + " "
                                        + (y + 4) + " " + (z + 7) + " stone",
                                "fill " + (x - 4) + " " + y + " " + z + " " + (x - 4) + " " + (y + 3) + " "
                                        + z + " stone",
                                "setblock " + (x - 5) + " " + y + " " + z + " minecraft:torch",
                                "time set midnight",
                                "gamerule doDaylightCycle false",
                            };
                            for (String c : cmds) {
                                pl.connection.sendCommand(c);
                            }
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[Luz] sala montada: antorcha en " + (x - 5) + "," + y + "," + z
                                            + ", muro en x=" + (x + 8) + ", pilar en " + (x - 4) + ","
                                            + y + "," + z + ". Pon /organellium light debug on para ver"
                                            + " el campo crudo."), false);
                            return 1;
                        })));

        dispatcher.register(root);
    }

    /**
     * [DELTA] P7 (2026-10-20): LA CONSULTA DE LA GRILLA DE SOLIDEZ (el instrumento del bug "la luz
     * atraviesa los muros que construi yo").
     *
     * <p>Dice, en un punto: que bloque hay, si el bloque OCLUYE (la regla de la grilla:
     * {@code canOcclude}), y que dice la GRILLA (la que lee el shader). Si la grilla no coincide con
     * el mundo => la grilla esta vieja => la luz atraviesa lo recien construido.
     */
    private static int solidInfo(CommandSourceStack source) {
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (mc.level == null) {
            source.sendFailure(Component.literal("[Luz] sin mundo"));
            return 0;
        }
        // El bloque al que APUNTA LA MIRA (si no hay mira, el del jugador).
        net.minecraft.core.BlockPos pos;
        if (mc.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit) {
            pos = hit.getBlockPos();
        } else if (mc.player != null) {
            pos = new net.minecraft.core.BlockPos(mc.player.getBlockX(), mc.player.getBlockY(), mc.player.getBlockZ());
        } else {
            source.sendFailure(Component.literal("[Luz] sin jugador"));
            return 0;
        }
        var state = mc.level.getBlockState(pos);
        boolean ocluye = state.canOcclude();
        boolean grilla = team.visceral.organellium.render.lighting.VoxelOccupancyBuffer
                .solidRel(pos.getX(), pos.getY(), pos.getZ());
        source.sendSuccess(() -> Component.literal(
                "[Luz] " + pos.toShortString() + " bloque=" + state.getBlock() + " ocluye=" + ocluye
                        + " GRILLA=" + grilla + " (mundo=" + ocluye + ")"), false);
        return 1;
    }

    /** Arranca el pregen en el server thread (los tickets deben tocarse ahi). */
    private static int startPregen(CommandSourceStack source, int radius) {
        net.minecraft.server.MinecraftServer server =
                net.minecraft.client.Minecraft.getInstance().getSingleplayerServer();
        if (server == null) {
            source.sendFailure(Component.literal("Pregen requiere single-player (servidor integrado)."));
            return 0;
        }
        server.execute(() -> {
            var driver = team.visceral.organellium.worldgen.OrganelliumPregenDriver.getInstance();
            if (!driver.start(server.overworld(), radius)) {
                source.sendFailure(Component.literal(
                        "Pregen ya en curso. Usa /organellium pregen stop."));
                return;
            }
            source.sendSuccess(() -> Component.literal(
                    "Pregen iniciado: radio=" + driver.radius() + " (" + driver.total()
                            + " chunks). Progreso en latest.log como [Pregen]."), false);
        });
        return 1;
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

    private static void sendReportToChat(CommandSourceStack source, String report) {
        for (String line : report.split("\n")) {
            if (line.isEmpty()) continue;
            source.sendSuccess(() -> Component.literal(line), false);
        }
    }
}
