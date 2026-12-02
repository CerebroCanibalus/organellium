// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.gui;

import com.google.common.collect.ImmutableList;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.ChatFormatting;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForgeConfig;
import team.visceral.organellium.api.options.structure.OptionFlag;
import team.visceral.organellium.api.options.structure.OptionGroup;
import team.visceral.organellium.api.options.structure.OptionImpact;
import team.visceral.organellium.api.options.structure.OptionImpl;
import team.visceral.organellium.api.options.structure.OptionPage;
import team.visceral.organellium.compat.MuiGuiScaleHook;
import team.visceral.organellium.glue.config.EngineSettings;
import team.visceral.cytoplasm.compat.workarounds.Workarounds;
import team.visceral.organellium.render.gl.arena.staging.MappedStagingBuffer;
import team.visceral.organellium.render.gl.device.RenderDevice;
import team.visceral.organellium.api.options.binding.compat.VanillaBooleanOptionBinding;
import team.visceral.organellium.render.gui.options.control.ControlValueFormatter;
import team.visceral.organellium.render.gui.options.control.CyclingControl;
import team.visceral.organellium.render.gui.options.control.SliderControl;
import team.visceral.organellium.render.gui.options.control.TickBoxControl;
import team.visceral.organellium.api.options.storage.MinecraftOptionsStorage;
import team.visceral.organellium.api.options.structure.OptionStorage;
import team.visceral.organellium.render.gui.options.FullscreenResolutionHelper;
import team.visceral.organellium.render.gui.options.storage.OrganelliumOptionsStorage;
import team.visceral.organellium.render.chunk.DynLightRadius;
import team.visceral.organellium.render.lighting.SkyLuminosity;
import team.visceral.organellium.render.chunk.compile.executor.ChunkBuilder;
import net.minecraft.client.*;
import net.minecraft.network.chat.Component;
import team.visceral.organellium.api.options.structure.StandardOptions;
import team.visceral.organellium.render.ShaderModBridge;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;

import java.util.ArrayList;
import java.util.List;

public class OrganelliumGameOptionPages {
    private static final OrganelliumOptionsStorage sodiumOpts = new OrganelliumOptionsStorage();
    private static final MinecraftOptionsStorage vanillaOpts = MinecraftOptionsStorage.INSTANCE;
    // Seccion Worldgen (2026-10-08): opciones de motor -> organellium-engine.properties.
    private static final team.visceral.organellium.render.gui.options.storage.EngineOptionsStorage engineOpts =
            new team.visceral.organellium.render.gui.options.storage.EngineOptionsStorage();
    // [DELTA] LUMINA (2026-10-21): seccion de iluminacion -> organellium-light.properties.
    private static final team.visceral.organellium.render.gui.options.storage.LuminaOptionsStorage luminaOpts =
            new team.visceral.organellium.render.gui.options.storage.LuminaOptionsStorage();

    private static int computeMaxRangeForRenderDistance(@SuppressWarnings("SameParameterValue") int injectedRenderDistance) {
        if(vanillaOpts.getData().renderDistance().values() instanceof OptionInstance.IntRange range) {
            injectedRenderDistance = Math.max(injectedRenderDistance, range.maxInclusive());
        }
        return injectedRenderDistance;
    }

    public static OptionPage general() {
        List<OptionGroup> groups = new ArrayList<>();

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.RENDERING)
                .add(OptionImpl.createBuilder(int.class, vanillaOpts)
                        .setId(StandardOptions.Option.RENDER_DISTANCE)
                        .setName(Component.translatable("options.renderDistance"))
                        .setTooltip(Component.translatable("sodium.options.view_distance.tooltip"))
                        .setControl(option -> new SliderControl(option, 2, computeMaxRangeForRenderDistance(32), 1, ControlValueFormatter.translateVariable("options.chunks")))
                        .setBinding((options, value) -> options.renderDistance().set(value), options -> options.renderDistance().get())
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, vanillaOpts)
                        .setId(StandardOptions.Option.SIMULATION_DISTANCE)
                        .setName(Component.translatable("options.simulationDistance"))
                        .setTooltip(Component.translatable("sodium.options.simulation_distance.tooltip"))
                        .setControl(option -> new SliderControl(option, 5, 32, 1, ControlValueFormatter.translateVariable("options.chunks")))
                        .setBinding((options, value) -> options.simulationDistance().set(value), options -> options.simulationDistance().get())
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, vanillaOpts)
                        .setId(StandardOptions.Option.BRIGHTNESS)
                        .setName(Component.translatable("options.gamma"))
                        .setTooltip(Component.translatable("sodium.options.brightness.tooltip"))
                        .setControl(opt -> new SliderControl(opt, 0, 100, 1, ControlValueFormatter.brightness()))
                        .setBinding((opts, value) -> opts.gamma().set(value * 0.01D), (opts) -> (int) (opts.gamma().get() / 0.01D))
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.WINDOW)
                .add(OptionImpl.createBuilder(int.class, vanillaOpts)
                        .setId(StandardOptions.Option.GUI_SCALE)
                        .setName(Component.translatable("options.guiScale"))
                        .setTooltip(Component.translatable("sodium.options.gui_scale.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, MuiGuiScaleHook.getMaxGuiScale(), 1, ControlValueFormatter.guiScale()))
                        .setBinding((opts, value) -> {
                            opts.guiScale().set(value);

                            Minecraft client = Minecraft.getInstance();
                            client.resizeDisplay();
                        }, opts -> opts.guiScale().get())
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, vanillaOpts)
                        .setId(StandardOptions.Option.FULLSCREEN)
                        .setName(Component.translatable("options.fullscreen"))
                        .setTooltip(Component.translatable("sodium.options.fullscreen.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> {
                            opts.fullscreen().set(value);

                            Minecraft client = Minecraft.getInstance();
                            Window window = client.getWindow();

                            if (window != null && window.isFullscreen() != opts.fullscreen().get()) {
                                window.toggleFullScreen();

                                // The client might not be able to enter full-screen mode
                                opts.fullscreen().set(window.isFullscreen());
                            }
                        }, (opts) -> opts.fullscreen().get())
                        .build())
                .addConditionally(!FullscreenResolutionHelper.isFullscreenResAlreadyAdded(), FullscreenResolutionHelper::createFullScreenResolutionOption)
                .add(OptionImpl.createBuilder(boolean.class, vanillaOpts)
                        .setId(StandardOptions.Option.VSYNC)
                        .setName(Component.translatable("options.vsync"))
                        .setTooltip(Component.translatable("sodium.options.v_sync.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding(new VanillaBooleanOptionBinding(Minecraft.getInstance().options.enableVsync()))
                        .setImpact(OptionImpact.VARIES)
                        .build())
                .add(OptionImpl.createBuilder(int.class, vanillaOpts)
                        .setId(StandardOptions.Option.MAX_FRAMERATE)
                        .setName(Component.translatable("options.framerateLimit"))
                        .setTooltip(Component.translatable("sodium.options.fps_limit.tooltip"))
                        .setControl(option -> new SliderControl(option, 10, 260, 10, ControlValueFormatter.fpsLimit()))
                        .setBinding((opts, value) -> {
                            opts.framerateLimit().set(value);
                            Minecraft.getInstance().getWindow().setFramerateLimit(value);
                        }, opts -> opts.framerateLimit().get())
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.INDICATORS)
                .add(OptionImpl.createBuilder(boolean.class, vanillaOpts)
                        .setId(StandardOptions.Option.VIEW_BOBBING)
                        .setName(Component.translatable("options.viewBobbing"))
                        .setTooltip(Component.translatable("sodium.options.view_bobbing.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding(new VanillaBooleanOptionBinding(Minecraft.getInstance().options.bobView()))
                        .build())
                .add(OptionImpl.createBuilder(AttackIndicatorStatus.class, vanillaOpts)
                        .setId(StandardOptions.Option.ATTACK_INDICATOR)
                        .setName(Component.translatable("options.attackIndicator"))
                        .setTooltip(Component.translatable("sodium.options.attack_indicator.tooltip"))
                        .setControl(opts -> new CyclingControl<>(opts, AttackIndicatorStatus.class, new Component[] { Component.translatable("options.off"), Component.translatable("options.attack.crosshair"), Component.translatable("options.attack.hotbar") }))
                        .setBinding((opts, value) -> opts.attackIndicator().set(value), (opts) -> opts.attackIndicator().get())
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, vanillaOpts)
                        .setId(StandardOptions.Option.AUTOSAVE_INDICATOR)
                        .setName(Component.translatable("options.autosaveIndicator"))
                        .setTooltip(Component.translatable("sodium.options.autosave_indicator.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.showAutosaveIndicator().set(value), opts -> opts.showAutosaveIndicator().get())
                        .build())
                .build());

        return new OptionPage(StandardOptions.Pages.GENERAL, Component.translatable("stat.generalButton"), ImmutableList.copyOf(groups));
    }

    public static OptionPage quality() {
        List<OptionGroup> groups = new ArrayList<>();

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.GRAPHICS)
                .add(OptionImpl.createBuilder(GraphicsStatus.class, vanillaOpts)
                        .setId(StandardOptions.Option.GRAPHICS_MODE)
                        .setName(Component.translatable("options.graphics"))
                        .setTooltip(Component.translatable("sodium.options.graphics_quality.tooltip"))
                        .setControl(option -> new CyclingControl<>(option, GraphicsStatus.class, new Component[] { Component.translatable("options.graphics.fast"), Component.translatable("options.graphics.fancy"), Component.translatable("options.graphics.fabulous").withStyle(ChatFormatting.ITALIC) }))
                        .setBinding(
                                (opts, value) -> opts.graphicsMode().set(value),
                                opts -> opts.graphicsMode().get())
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.DETAILS)
                .add(OptionImpl.createBuilder(CloudStatus.class, vanillaOpts)
                        .setId(StandardOptions.Option.CLOUDS)
                        .setName(Component.translatable("options.renderClouds"))
                        .setTooltip(Component.translatable("sodium.options.clouds_quality.tooltip"))
                        .setControl(option -> new CyclingControl<>(option, CloudStatus.class, new Component[] { Component.translatable("options.off"), Component.translatable("options.graphics.fast"), Component.translatable("options.graphics.fancy") }))
                        .setBinding((opts, value) -> {
                            opts.cloudStatus().set(value);

                            if (Minecraft.useShaderTransparency()) {
                                RenderTarget framebuffer = Minecraft.getInstance().levelRenderer.getCloudsTarget();
                                if (framebuffer != null) {
                                    framebuffer.clear(Minecraft.ON_OSX);
                                }
                            }
                        }, opts -> opts.cloudStatus().get())
                        .setImpact(OptionImpact.LOW)
                        .build())
                .add(OptionImpl.createBuilder(OrganelliumOptions.GraphicsQuality.class, sodiumOpts)
                        .setId(StandardOptions.Option.WEATHER)
                        .setName(Component.translatable("soundCategory.weather"))
                        .setTooltip(Component.translatable("sodium.options.weather_quality.tooltip"))
                        .setControl(option -> new CyclingControl<>(option, OrganelliumOptions.GraphicsQuality.class))
                        .setBinding((opts, value) -> opts.quality.weatherQuality = value, opts -> opts.quality.weatherQuality)
                        .setImpact(OptionImpact.MEDIUM)
                        .build())
                .add(OptionImpl.createBuilder(OrganelliumOptions.GraphicsQuality.class, sodiumOpts)
                        .setId(StandardOptions.Option.LEAVES)
                        .setName(Component.translatable("sodium.options.leaves_quality.name"))
                        .setTooltip(Component.translatable("sodium.options.leaves_quality.tooltip"))
                        .setControl(option -> new CyclingControl<>(option, OrganelliumOptions.GraphicsQuality.class))
                        .setBinding((opts, value) -> opts.quality.leavesQuality = value, opts -> opts.quality.leavesQuality)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.LEAVES_CULLING)
                        .setName(Component.translatable("organellium.options.leaves_culling.name"))
                        .setTooltip(Component.translatable("organellium.options.leaves_culling.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.quality.leavesCulling = value, opts -> opts.quality.leavesCulling)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(ParticleStatus.class, vanillaOpts)
                        .setId(StandardOptions.Option.PARTICLES)
                        .setName(Component.translatable("options.particles"))
                        .setTooltip(Component.translatable("sodium.options.particle_quality.tooltip"))
                        .setControl(option -> new CyclingControl<>(option, ParticleStatus.class, new Component[] { Component.translatable("options.particles.all"), Component.translatable("options.particles.decreased"), Component.translatable("options.particles.minimal") }))
                        .setBinding((opts, value) -> opts.particles().set(value), (opts) -> opts.particles().get())
                        .setImpact(OptionImpact.MEDIUM)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, vanillaOpts)
                        .setId(StandardOptions.Option.SMOOTH_LIGHT)
                        .setName(Component.translatable("options.ao"))
                        .setTooltip(Component.translatable("sodium.options.smooth_lighting.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.ambientOcclusion().set(value), opts -> opts.ambientOcclusion().get())
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, vanillaOpts)
                        .setId(StandardOptions.Option.BIOME_BLEND)
                        .setName(Component.translatable("options.biomeBlendRadius"))
                        .setTooltip(Component.translatable("sodium.options.biome_blend.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 7, 1, ControlValueFormatter.biomeBlend()))
                        .setBinding((opts, value) -> opts.biomeBlendRadius().set(value), opts -> opts.biomeBlendRadius().get())
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, vanillaOpts)
                        .setId(StandardOptions.Option.ENTITY_DISTANCE)
                        .setName(Component.translatable("options.entityDistanceScaling"))
                        .setTooltip(Component.translatable("sodium.options.entity_distance.tooltip"))
                        .setControl(option -> new SliderControl(option, 50, 500, 25, ControlValueFormatter.percentage()))
                        .setBinding((opts, value) -> opts.entityDistanceScaling().set(value / 100.0), opts -> Math.round(opts.entityDistanceScaling().get().floatValue() * 100.0F))
                        .setImpact(OptionImpact.MEDIUM)
                        .build()
                )
                .add(OptionImpl.createBuilder(boolean.class, vanillaOpts)
                        .setId(StandardOptions.Option.ENTITY_SHADOWS)
                        .setName(Component.translatable("options.entityShadows"))
                        .setTooltip(Component.translatable("sodium.options.entity_shadows.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.entityShadows().set(value), opts -> opts.entityShadows().get())
                        .setImpact(OptionImpact.LOW)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.VIGNETTE)
                        .setName(Component.translatable("sodium.options.vignette.name"))
                        .setTooltip(Component.translatable("sodium.options.vignette.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.quality.enableVignette = value, opts -> opts.quality.enableVignette)
                        .setImpact(OptionImpact.LOW)
                        .build())
                .build());


        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.MIPMAPS)
                .add(OptionImpl.createBuilder(int.class, vanillaOpts)
                        .setId(StandardOptions.Option.MIPMAP_LEVEL)
                        .setName(Component.translatable("options.mipmapLevels"))
                        .setTooltip(Component.translatable("sodium.options.mipmap_levels.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 4, 1, ControlValueFormatter.multiplier()))
                        .setBinding((opts, value) -> opts.mipmapLevels().set(value), opts -> opts.mipmapLevels().get())
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_ASSET_RELOAD)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.SORTING)
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.TRANSLUCENT_FACE_SORTING)
                        .setName(Component.translatable("sodium.options.translucent_face_sorting.name"))
                        .setTooltip(Component.translatable("sodium.options.translucent_face_sorting.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.VARIES)
                        .setBinding((opts, value) -> opts.performance.useTranslucentFaceSorting = value, opts -> opts.performance.useTranslucentFaceSorting)
                        .setEnabled(!ShaderModBridge.isNvidiumEnabled())
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                // [DELTA] 2026-10-22: el ANALIZADOR del backend Vulkan (NONE/STATIC/DYNAMIC). Medido:
                // DYNAMIC baja de 100% a 20,7% de las secciones => ~79% deja de gastar uno de los 15
                // slots de re-sort por frame. Default ON (json del jugador); no tiene drawback visual
                // (lo verifico el General frente a agua y vidrio). (^-^)
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.TRANSLUCENT_QUAD_ANALYZER)
                        .setName(Component.translatable("organellium.options.translucent_quad_analyzer.name"))
                        .setTooltip(Component.translatable("organellium.options.translucent_quad_analyzer.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.MEDIUM)
                        .setBinding((opts, value) -> opts.performance.useTranslucentQuadAnalyzer = value,
                                opts -> opts.performance.useTranslucentQuadAnalyzer)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.LIGHTING)
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.USE_QUAD_NORMALS_FOR_LIGHTING)
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.LOW)
                        .setBinding((opts, value) -> opts.quality.useQuadNormalsForShading = value, opts -> opts.quality.useQuadNormalsForShading)
                        .setEnabled(!NeoForgeConfig.CLIENT.experimentalForgeLightPipelineEnabled.get())
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                // [DELTA] L2-Vulkan (2026-10-19): RADIO de la luz dinamica/coloreada. Es una perilla de
                // JUGADOR (persistida en organellium-options.json como el resto), no un system property.
                // El slider recorre INDICES de la escalera geometrica (DynLightRadius.STEPS): indice 0 =
                // 32 bloques (default/minimo) y el ultimo = 512. El mapeo radio<->thumb es NO lineal
                // (cada escalon ~duplica el area iluminada); el formatter traduce indice -> radio.
                // No lleva flags: el radio se lee por frame (DynLightState.radius), no en el build.
                .add(OptionImpl.createBuilder(int.class, sodiumOpts)
                        .setId(StandardOptions.Option.DYNAMIC_LIGHT_RADIUS)
                        .setName(Component.translatable("organellium.options.dynamic_light_radius.name"))
                        .setTooltip(Component.translatable("organellium.options.dynamic_light_radius.tooltip"))
                        // El formatter traduce INDICE -> radio: la posicion del thumb es lineal en el
                        // indice y el RADIO resultante es NO lineal (32, 45, 64, ... 512). Se inlinea
                        // a proposito: `ControlValueFormatter` es un archivo [UPSTREAM via rebrand] y
                        // tocarlo dispararia UPSTREAM_DRIFTED en `gen_modules.py --check`.
                        .setControl(o -> new SliderControl(o, 0, DynLightRadius.count() - 1, 1,
                                index -> Component.translatable(
                                        "organellium.options.dynamic_light_radius.value",
                                        DynLightRadius.step(index))))
                        .setImpact(OptionImpact.LOW)
                        .setBinding((opts, index) -> opts.quality.dynamicLightRadius = DynLightRadius.step(index),
                                opts -> DynLightRadius.indexOf(opts.quality.dynamicLightRadius))
                        .build())
                // [DELTA] C2b (2026-10-19): las DOS escaleras de luz de CIELO. Son una sola cosa (dia y
                // noche son las dos mitades del mismo termino), y por eso van juntas y con la MISMA
                // forma: el slider recorre 4 indices y el formatter traduce indice -> etiqueta. Sin
                // flags: se leen por frame (como el radio), asi que no hay reload ni restart.
                .add(OptionImpl.createBuilder(int.class, sodiumOpts)
                        .setId(StandardOptions.Option.NIGHT_LUMINOSITY)
                        .setName(Component.translatable("organellium.options.night_luminosity.name"))
                        .setTooltip(Component.translatable("organellium.options.night_luminosity.tooltip"))
                        .setControl(o -> new SliderControl(o, 0, SkyLuminosity.count() - 1, 1,
                                index -> Component.translatable(SkyLuminosity.labelKey("night_luminosity", index))))
                        .setImpact(OptionImpact.LOW)
                        .setBinding((opts, index) -> opts.quality.nightLuminosity = index,
                                opts -> SkyLuminosity.clampIndex(opts.quality.nightLuminosity))
                        .build())
                .add(OptionImpl.createBuilder(int.class, sodiumOpts)
                        .setId(StandardOptions.Option.DAY_LUMINOSITY)
                        .setName(Component.translatable("organellium.options.day_luminosity.name"))
                        .setTooltip(Component.translatable("organellium.options.day_luminosity.tooltip"))
                        .setControl(o -> new SliderControl(o, 0, SkyLuminosity.count() - 1, 1,
                                index -> Component.translatable(SkyLuminosity.labelKey("day_luminosity", index))))
                        .setImpact(OptionImpact.LOW)
                        .setBinding((opts, index) -> opts.quality.dayLuminosity = index,
                                opts -> SkyLuminosity.clampIndex(opts.quality.dayLuminosity))
                        .build())
                .build());

        return new OptionPage(StandardOptions.Pages.QUALITY, Component.translatable("sodium.options.pages.quality"), ImmutableList.copyOf(groups));
    }

    public static OptionPage performance() {
        List<OptionGroup> groups = new ArrayList<>();

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.CHUNK_UPDATES)
                .add(OptionImpl.createBuilder(int.class, sodiumOpts)
                        .setId(StandardOptions.Option.CHUNK_UPDATE_THREADS)
                        .setName(Component.translatable("sodium.options.chunk_update_threads.name"))
                        .setTooltip(Component.translatable("sodium.options.chunk_update_threads.tooltip"))
                        .setControl(o -> new SliderControl(o, 0, ChunkBuilder.getMaxThreadCount(), 1, ControlValueFormatter.quantityOrDisabled("threads", "Default")))
                        .setImpact(OptionImpact.HIGH)
                        .setBinding((opts, value) -> opts.performance.chunkBuilderThreads = value, opts -> opts.performance.chunkBuilderThreads)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build()
                )
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.DEFFER_CHUNK_UPDATES)
                        .setName(Component.translatable("sodium.options.always_defer_chunk_updates.name"))
                        .setTooltip(Component.translatable("sodium.options.always_defer_chunk_updates.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.HIGH)
                        .setBinding((opts, value) -> opts.performance.alwaysDeferChunkUpdates = value, opts -> opts.performance.alwaysDeferChunkUpdates)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_UPDATE)
                        .build())
                .build()
        );

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.RENDERING_CULLING)
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.BLOCK_FACE_CULLING)
                        .setName(Component.translatable("sodium.options.use_block_face_culling.name"))
                        .setTooltip(Component.translatable("sodium.options.use_block_face_culling.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.MEDIUM)
                        .setBinding((opts, value) -> opts.performance.useBlockFaceCulling = value, opts -> opts.performance.useBlockFaceCulling)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build()
                )
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.COMPACT_VERTEX_FORMAT)
                        .setName(Component.translatable("sodium.options.use_compact_vertex_format.name"))
                        .setTooltip(Component.translatable("sodium.options.use_compact_vertex_format.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setEnabled(!ShaderModBridge.areShadersEnabled())
                        .setImpact(OptionImpact.MEDIUM)
                        .setBinding((opts, value) -> {
                            opts.performance.useCompactVertexFormat = value;
                        }, opts -> opts.performance.useCompactVertexFormat)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build()
                )
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.FOG_OCCLUSION)
                        .setName(Component.translatable("sodium.options.use_fog_occlusion.name"))
                        .setTooltip(Component.translatable("sodium.options.use_fog_occlusion.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.performance.useFogOcclusion = value, opts -> opts.performance.useFogOcclusion)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_UPDATE)
                        .build()
                )
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.ENTITY_CULLING)
                        .setName(Component.translatable("sodium.options.use_entity_culling.name"))
                        .setTooltip(Component.translatable("sodium.options.use_entity_culling.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.MEDIUM)
                        .setBinding((opts, value) -> opts.performance.useEntityCulling = value, opts -> opts.performance.useEntityCulling)
                        .build()
                )
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.ANIMATE_VISIBLE_TEXTURES)
                        .setName(Component.translatable("sodium.options.animate_only_visible_textures.name"))
                        .setTooltip(Component.translatable("sodium.options.animate_only_visible_textures.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.HIGH)
                        .setBinding((opts, value) -> opts.performance.animateOnlyVisibleTextures = value, opts -> opts.performance.animateOnlyVisibleTextures)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_UPDATE)
                        .build()
                )
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.RENDER_PASS_OPTIMIZATION)
                        .setName(Component.translatable("organellium.options.use_render_pass_optimization.name"))
                        .setTooltip(Component.translatable("organellium.options.use_render_pass_optimization.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.LOW)
                        .setBinding((opts, value) -> opts.performance.useRenderPassOptimization = value, opts -> opts.performance.useRenderPassOptimization)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.NO_ERROR_CONTEXT)
                        .setName(Component.translatable("sodium.options.use_no_error_context.name"))
                        .setTooltip(Component.translatable("sodium.options.use_no_error_context.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.LOW)
                        .setBinding((opts, value) -> opts.performance.useNoErrorGLContext = value, opts -> opts.performance.useNoErrorGLContext)
                        .setEnabled(supportsNoErrorContext())
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .build());

        return new OptionPage(StandardOptions.Pages.PERFORMANCE, Component.translatable("sodium.options.pages.performance"), ImmutableList.copyOf(groups));
    }

    private static boolean supportsNoErrorContext() {
        GLCapabilities capabilities = GL.getCapabilities();
        return (capabilities.OpenGL46 || capabilities.GL_KHR_no_error)
                && !Workarounds.isWorkaroundEnabled(Workarounds.Reference.NO_ERROR_CONTEXT_UNSUPPORTED);
    }

    public static OptionPage advanced() {
        List<OptionGroup> groups = new ArrayList<>();

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.CPU_SAVING)
                .add(OptionImpl.createBuilder(boolean.class, sodiumOpts)
                        .setId(StandardOptions.Option.PERSISTENT_MAPPING)
                        .setName(Component.translatable("sodium.options.use_persistent_mapping.name"))
                        .setTooltip(Component.translatable("sodium.options.use_persistent_mapping.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.MEDIUM)
                        .setEnabled(MappedStagingBuffer.isSupported(RenderDevice.INSTANCE))
                        .setBinding((opts, value) -> opts.advanced.useAdvancedStagingBuffers = value, opts -> opts.advanced.useAdvancedStagingBuffers)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build()
                )
                .add(OptionImpl.createBuilder(int.class, sodiumOpts)
                        .setId(StandardOptions.Option.CPU_FRAMES_AHEAD)
                        .setName(Component.translatable("sodium.options.cpu_render_ahead_limit.name"))
                        .setTooltip(Component.translatable("sodium.options.cpu_render_ahead_limit.tooltip"))
                        .setControl(opt -> new SliderControl(opt, 0, 9, 1, ControlValueFormatter.translateVariable("sodium.options.cpu_render_ahead_limit.value")))
                        .setBinding((opts, value) -> opts.advanced.cpuRenderAheadLimit = value, opts -> opts.advanced.cpuRenderAheadLimit)
                        .build()
                )
                .build());

        return new OptionPage(StandardOptions.Pages.ADVANCED, Component.translatable("sodium.options.pages.advanced"), ImmutableList.copyOf(groups));
    }

    /**
     * Seccion Worldgen (2026-10-08): opciones de motor para el jugador, cada
     * una con nombre + tooltip explicativos. Persistencia = mismo archivo que
     * el auto-tune (organellium-engine.properties); todos los flags se leen en
     * static final -> REQUIRES_GAME_RESTART (la UI avisa en Apply).
     */
    /**
     * [DELTA] (2026-10-29) ETIQUETA ROJA de "esto queda clavado al mundo".
     *
     * <p>La piden las opciones que cambian el TERRENO: motor, dither, corona, oceanos. Cambiarlas
     * despues de generar NO regenera lo ya generado, asi que el mundo queda partido en dos estilos
     * y no hay forma de arreglarlo sin borrar la region. Eso tiene que leerse ANTES de tocarlo, no
     * despues. (x_x)</p>
     */
    private static net.minecraft.network.chat.MutableComponent avisoMundo() {
        return Component.translatable("organellium.options.worldgen.bloqueado")
                .withStyle(ChatFormatting.RED);
    }

    public static OptionPage worldgen() {
        List<OptionGroup> groups = new ArrayList<>();

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.WORLDGEN)
                // [DELTA] (2026-10-29) EL MOTOR, con DOS valores y no un booleano: MARX (CPU) y LENIN
                // (GPU, experimental). El primer arranque ya escribio cual toca; a partir de ahi manda
                // el jugador. El ciclado solo muestra los dos, sin "auto": la eleccion automatica
                // ocurre UNA vez y no vuelve a decidir. (o_-)
                .add(OptionImpl.createBuilder(EngineSettings.Motor.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_ENGINE)
                        .setName(Component.translatable("organellium.options.worldgen.engine.name"))
                        // [DELTA] (2026-10-29) TOOLTIP DINAMICO: se muestra SOLO el texto del motor
                        // elegido, no los dos mezclados. El jugador tiene que leer lo que pasa SI
                        // ELIGE ESE. Y arriba, en ROJO, el aviso de que esto queda clavado al
                        // mundo: cambiarlo despues no regenera lo ya generado, lo parte. (o_-)
                        .setTooltipSupplier(() -> Component.empty()
                                .append(Component.translatable("organellium.options.worldgen.engine.bloqueado")
                                        .withStyle(ChatFormatting.RED))
                                .append("\n\n")
                                .append(Component.translatable(
                                        engineOpts.getData().engine == EngineSettings.Motor.MARX
                                                ? "organellium.options.worldgen.engine.marx.tooltip"
                                                : "organellium.options.worldgen.engine.lenin.tooltip")))
                        .setControl(option -> new CyclingControl<>(option, EngineSettings.Motor.class))
                        .setBinding((opts, value) -> opts.engine = value, opts -> opts.engine)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                // El motor paralelo de CPU solo tiene sentido con MARX: en LENIN el trabajo lo hace el
                // device y este flag no cambia nada. Se APAGA (gris) en vez de esconderse, para que el
                // jugador vea que existe y por que no aplica. (o_-)
                .add(OptionImpl.createBuilder(boolean.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_ENGINE_MOTOR)
                        .setName(Component.translatable("organellium.options.worldgen.motor.name"))
                        .setTooltip(Component.translatable("organellium.options.worldgen.motor.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.motor = value, opts -> opts.motor)
                        .setEnabledPredicate(() -> engineOpts.getData().engine == EngineSettings.Motor.MARX)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_RUST_SURFACE)
                        .setName(Component.translatable("organellium.options.worldgen.rust_surface.name"))
                        .setTooltip(Component.translatable("organellium.options.worldgen.rust_surface.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.rustSurface = value, opts -> opts.rustSurface)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_FAST_NOISE)
                        .setName(Component.translatable("organellium.options.worldgen.fast_noise.name"))
                        .setTooltip(Component.translatable("organellium.options.worldgen.fast_noise.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.fastNoise = value, opts -> opts.fastNoise)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_SMOOTH_SENDING)
                        .setName(Component.translatable("organellium.options.worldgen.smooth_sending.name"))
                        .setTooltip(Component.translatable("organellium.options.worldgen.smooth_sending.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.smoothSending = value, opts -> opts.smoothSending)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                // [DELTA] (2026-10-29) HILOS POR MOTOR. Uno por motor, y cada uno escribe una clave
                // DISTINTA: si compartieran una, cambiar el motor moveria los hilos del otro sin
                // avisar. 0 = automatico (deja el valor de siempre). (o_-)
                .add(OptionImpl.createBuilder(int.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_HILOS_MARX)
                        .setName(Component.translatable("organellium.options.worldgen.hilos_marx.name"))
                        .setTooltip(Component.translatable("organellium.options.worldgen.hilos_marx.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 32, 1, ControlValueFormatter.number()))
                        .setBinding((opts, value) -> opts.hilosMarx = value, opts -> opts.hilosMarx)
                        .setEnabledPredicate(() -> engineOpts.getData().engine == EngineSettings.Motor.MARX)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(int.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_HILOS_LENIN)
                        .setName(Component.translatable("organellium.options.worldgen.hilos_lenin.name"))
                        .setTooltip(Component.translatable("organellium.options.worldgen.hilos_lenin.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 32, 1, ControlValueFormatter.number()))
                        .setBinding((opts, value) -> opts.hilosLenin = value, opts -> opts.hilosLenin)
                        .setEnabledPredicate(() -> engineOpts.getData().engine == EngineSettings.Motor.LENIN)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                // [DELTA] (2026-10-29) MEJORAS VISUALES DEL WORLDGEN: son de LENIN (las aplica el
                // coral, que es el camino GPU). En MARX se apagan en gris en vez de mentir con un
                // interruptor que no cambia nada. CAMBIAN EL MUNDO => etiqueta roja en el tooltip.
                .add(OptionImpl.createBuilder(int.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_BIOMAS_FRANJA)
                        .setName(Component.translatable("organellium.options.worldgen.biomas_franja.name"))
                        .setTooltipSupplier(() -> avisoMundo()
                                .append("\n\n")
                                .append(Component.translatable("organellium.options.worldgen.biomas_franja.tooltip")))
                        .setControl(option -> new SliderControl(option, 0, 16, 1, ControlValueFormatter.number()))
                        .setBinding((opts, value) -> opts.biomasFranja = value, opts -> opts.biomasFranja)
                        .setEnabledPredicate(() -> engineOpts.getData().engine == EngineSettings.Motor.LENIN)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_BIOMAS_DITHER)
                        .setName(Component.translatable("organellium.options.worldgen.biomas_dither.name"))
                        .setTooltipSupplier(() -> avisoMundo()
                                .append("\n\n")
                                .append(Component.translatable("organellium.options.worldgen.biomas_dither.tooltip")))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.biomasDither = value, opts -> opts.biomasDither)
                        .setEnabledPredicate(() -> engineOpts.getData().engine == EngineSettings.Motor.LENIN)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_BIOMAS_CORONA)
                        .setName(Component.translatable("organellium.options.worldgen.biomas_corona.name"))
                        .setTooltipSupplier(() -> avisoMundo()
                                .append("\n\n")
                                .append(Component.translatable("organellium.options.worldgen.biomas_corona.tooltip")))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.biomasCorona = value, opts -> opts.biomasCorona)
                        .setEnabledPredicate(() -> engineOpts.getData().engine == EngineSettings.Motor.LENIN)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(int.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_OCEANOS_PROFUNDIDAD)
                        .setName(Component.translatable("organellium.options.worldgen.oceanos_profundidad.name"))
                        .setTooltipSupplier(() -> avisoMundo()
                                .append("\n\n")
                                .append(Component.translatable("organellium.options.worldgen.oceanos_profundidad.tooltip")))
                        .setControl(option -> new SliderControl(option, 0, 24, 1, ControlValueFormatter.number()))
                        .setBinding((opts, value) -> opts.oceanosProfundidad = value, opts -> opts.oceanosProfundidad)
                        .setEnabledPredicate(() -> engineOpts.getData().engine == EngineSettings.Motor.LENIN)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(int.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_OCEANOS_TRANSICION)
                        .setName(Component.translatable("organellium.options.worldgen.oceanos_transicion.name"))
                        .setTooltipSupplier(() -> avisoMundo()
                                .append("\n\n")
                                .append(Component.translatable("organellium.options.worldgen.oceanos_transicion.tooltip")))
                        .setControl(option -> new SliderControl(option, 8, 128, 8, ControlValueFormatter.number()))
                        .setBinding((opts, value) -> opts.oceanosTransicion = value, opts -> opts.oceanosTransicion)
                        .setEnabledPredicate(() -> engineOpts.getData().engine == EngineSettings.Motor.LENIN)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .build());

        // [DELTA] (2026-10-31) EL LOD EXPERIMENTAL, EN SU PROPIA SECCION.
        //
        // Va en su PROPIO grupo (no dentro del del motor) porque no es una perilla del worldgen: es
        // un subsistema entero (el terreno lejano por voxels) que todavia esta en rewrite. Y va
        // APAGADO por defecto: mientras no tenga objetivo visual cerrado, encenderlo es una
        // decision del jugador, no algo que le pasa sin pedirlo. (o_-)
        //
        // El interruptor es el MAESTRO (`LodSwitch`): enciende lo que DIBUJA (el anillo desde el
        // almacen), no el camino de alturas ni el cargador de chunks, que son de desarrollo y
        // siguen apagados. El system property `organellium.lod.*` sigue mandando por encima, para
        // los A/B y los gametests.
        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.WORLDGEN_LOD)
                .add(OptionImpl.createBuilder(boolean.class, engineOpts)
                        .setId(StandardOptions.Option.WORLDGEN_LOD_EXPERIMENTAL)
                        .setName(Component.translatable("organellium.options.worldgen.lod.name"))
                        .setTooltipSupplier(() -> Component.empty()
                                .append(Component.translatable("organellium.options.worldgen.lod.aviso")
                                        .withStyle(ChatFormatting.YELLOW))
                                .append("\n\n")
                                .append(Component.translatable("organellium.options.worldgen.lod.tooltip")))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.lod = value, opts -> opts.lod)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .build());

        return new OptionPage(StandardOptions.Pages.WORLDGEN,
                Component.translatable("organellium.options.pages.worldgen"),
                ImmutableList.copyOf(groups));
    }

    /**
     * [DELTA] LUMINA (2026-10-21): la seccion de ILUMINACION del menu de opciones: las cuatro
     * perillas que el General pidio (resolucion, sombras de entidades, sombras de bloques y el motor
     * entero). Persistencia = {@code config/organellium-light.properties} (el mismo archivo que
     * escribe el motor en la primera jugada); los flags se leen en static final =&gt;
     * REQUIRES_GAME_RESTART (la UI avisa en Apply).
     */
    public static OptionPage lumina() {
        List<OptionGroup> groups = new ArrayList<>();

        groups.add(OptionGroup.createBuilder()
                .setId(StandardOptions.Group.LIGHTING)
                .add(OptionImpl.createBuilder(boolean.class, luminaOpts)
                        .setId(StandardOptions.Option.LUMINA_ENGINE)
                        .setName(Component.translatable("organellium.options.lumina.engine.name"))
                        .setTooltip(Component.translatable("organellium.options.lumina.engine.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.engine = value, opts -> opts.engine)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(team.visceral.organellium.glue.config.LuminaQuality.class, luminaOpts)
                        .setId(StandardOptions.Option.LUMINA_RESOLUTION)
                        .setName(Component.translatable("organellium.options.lumina.resolution.name"))
                        .setTooltip(Component.translatable("organellium.options.lumina.resolution.tooltip"))
                        .setControl(option -> new CyclingControl<>(option, team.visceral.organellium.glue.config.LuminaQuality.class))
                        .setBinding((opts, value) -> opts.resolution = value.lattice,
                                opts -> team.visceral.organellium.glue.config.LuminaQuality.ofLattice(opts.resolution))
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, luminaOpts)
                        .setId(StandardOptions.Option.LUMINA_ENTITY_SHADOWS)
                        .setName(Component.translatable("organellium.options.lumina.entity_shadows.name"))
                        .setTooltip(Component.translatable("organellium.options.lumina.entity_shadows.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.entityShadows = value, opts -> opts.entityShadows)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, luminaOpts)
                        .setId(StandardOptions.Option.LUMINA_BLOCK_SHADOWS)
                        .setName(Component.translatable("organellium.options.lumina.block_shadows.name"))
                        .setTooltip(Component.translatable("organellium.options.lumina.block_shadows.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((opts, value) -> opts.blockShadows = value, opts -> opts.blockShadows)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .add(OptionImpl.createBuilder(team.visceral.organellium.glue.config.CajaCalidad.class, luminaOpts)
                        .setId(StandardOptions.Option.LUMINA_BOX)
                        .setName(Component.translatable("organellium.options.lumina.box.name"))
                        .setTooltip(Component.translatable("organellium.options.lumina.box.tooltip"))
                        .setControl(option -> new CyclingControl<>(option,
                                team.visceral.organellium.glue.config.CajaCalidad.class))
                        // [DELTA] LUMINA PERF (2026-12-02): la caja NO vive en el archivo de LUMINA,
                        // vive en el del MOTOR (`organellium-engine.properties`), que es de donde la
                        // lee `VoxelOccupancyBuffer` al arrancar. El binding escribe ahi: si se guardara
                        // en el otro archivo, el menu ensenaria un valor y el motor usaria otro.
                        .setBinding((opts, value) -> {
                                    try {
                                        team.visceral.organellium.glue.config.EngineAutoConfig.writeUserValue(
                                                team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.CLAVE_CAJA,
                                                Integer.toString(value.secciones));
                                    } catch (java.io.IOException e) {
                                        org.slf4j.LoggerFactory.getLogger("Organellium")
                                                .error("[caja] no se pudo guardar el alcance de la luz", e);
                                    }
                                },
                                opts -> team.visceral.organellium.glue.config.CajaCalidad.de(
                                        team.visceral.organellium.glue.config.OrganelliumFlags.getInt(
                                                team.visceral.organellium.render.lighting.VoxelOccupancyBuffer.CLAVE_CAJA,
                                                20)))
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_GAME_RESTART)
                        .build())
                .build());

        return new OptionPage(StandardOptions.Pages.LUMINA,
                Component.translatable("organellium.options.pages.lumina"),
                ImmutableList.copyOf(groups));
    }

    public static OptionStorage<Options> getVanillaOpts() {
        return vanillaOpts;
    }

    public static OptionStorage<OrganelliumOptions> getSodiumOpts() {
        return sodiumOpts;
    }
}
