// [DELTA]
package team.visceral.organellium.render.gui;

import net.minecraft.network.chat.Component;
import net.vulkanmod.config.gui.ModSettingsRegistry;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.CyclingOption;
import net.vulkanmod.config.option.SwitchOption;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.config.CajaCalidad;
import team.visceral.organellium.glue.config.EngineAutoConfig;
import team.visceral.organellium.glue.config.LuminaConfig;
import team.visceral.organellium.glue.config.LuminaQuality;
import team.visceral.organellium.glue.config.LuminaSettings;
import team.visceral.organellium.glue.config.OrganelliumFlags;
import team.visceral.organellium.render.lighting.VoxelOccupancyBuffer;

/**
 * [DELTA] LUMINA (2026-10-21): LAS PERILLAS DE LUMINA EN LA PANTALLA QUE SE ABRE DE VERDAD.
 *
 * <p><b>DE DONDE SALE CADA COSA</b>: el vendor tiene un registro publico de entradas de mod
 * ({@link ModSettingsRegistry#addModEntry}) que es lo que dibuja el icono y los botones de pagina
 * en la columna izquierda de su pantalla. Desde 2026-10-22 la entrada la instala
 * {@link OrganelliumVendorMenu} (UNA sola, con nuestro nombre) y esta clase solo APORTA sus bloques
 * ({@link #luminaBlocks()}, que van dentro de Graficos, y {@link #performanceBlocks()}).
 * </p>
 *
 * <p>[DELTA] (2026-11-15) ESTO ES EL UNICO MENU: la pantalla paralela del camino GL
 * ({@code OrganelliumVideoOptionsScreen}, retirada en la auditoria del playtest) obligaba a mantener
 * cada perilla DOS veces. Ahora el backend canonico es Vulkan y esta clase alimenta la unica
 * pantalla que existe.</p>
 *
 * <p><b>EL ESTADO</b>: el MISMO {@link LuminaSettings} (el POJO del archivo
 * {@code config/organellium-light.properties}). El getter de cada opcion lee el valor EFECTIVO del
 * motor ({@link LuminaConfig}, que ya aplica -D > archivo > default) y el setter escribe en el
 * POJO; el "Apply" de la pantalla lo persiste en el archivo. Los cambios se aplican al
 * <b>reiniciar</b> (los flags del motor se leen en {@code static final}).</p>
 */
public final class LuminaVendorOptions {

    /** El estado vivo (se recarga del archivo cada vez que se abre la pantalla). */
    private static LuminaSettings settings = LuminaSettings.load();

    private LuminaVendorOptions() {
    }

    /**
     * Persiste las perillas de LUMINA en {@code organellium-light.properties}. Lo llama el "Apply" de
     * la entrada unificada del menu ({@link OrganelliumVendorMenu}). (^-^)
     */
    public static void persistSettings() {
        settings.persist();
        Organellium.logger().info(
                "[LUMINA] cambios guardados en organellium-light.properties (se aplican al reiniciar)");
    }

    /**
     * [DELTA] 2026-10-22: LUMINA ya NO es una pagina aparte. El General lo dijo claro: "LUMINA deberia
     * estar en graficos". Y tiene razon por la via obvia: la iluminacion es COMO SE VE EL MUNDO, no un
     * cajon tecnico; el jugador que quiere tocar la luz abre Graficos, igual que abre Graficos para las
     * nubes. Asi que esto devuelve BLOQUES y los coloca {@link OrganelliumVendorMenu} en esa pagina.
     * (^-^)
     */
    public static OptionBlock[] luminaBlocks() {
        settings = LuminaSettings.load();          // recarga del archivo (el jugador pudo editarlo a mano)
        // [DELTA] (2026-11-15) DOS BLOQUES: el MOTOR (LUMINA y sus sombras) y la LUZ DEL JUGADOR
        // (radio de la luz dinamica, brillo del dia y de la noche). Los tres ultimos vivian SOLO en
        // la pantalla del camino GL, que se retiro: son perillas del motor de luz de verdad
        // (`DynLightState` y `OrganelliumLightmap` los leen en el camino Vulkan), asi que sin esto
        // el jugador del playtest se quedaba sin ellas. (o_O)
        return new OptionBlock[] {
                new OptionBlock(
                        Component.translatable("organellium.options.blocks.lighting").getString(),
                        new net.vulkanmod.config.option.Option<?>[] {
                                engineOption(),
                                resolutionOption(),
                                entityShadowsOption(),
                                blockShadowsOption(),
                                bloom3dOption(),
                                boxOption()
                        }),
                new OptionBlock(
                        Component.translatable("organellium.options.blocks.light_world").getString(),
                        new net.vulkanmod.config.option.Option<?>[] {
                                dynamicLightOption(),
                                dynamicLightRadiusOption(),
                                dayLuminosityOption(),
                                nightLuminosityOption()
                        })
        };
    }

    /**
     * El bloque del ANALIZADOR de translucidos, para la pagina de RENDIMIENTO (es una perilla de
     * jugador con default ON: medido, DYNAMIC cae de 100% a 20,7% de las secciones). (^-^)
     */
    public static OptionBlock[] performanceBlocks() {
        return new OptionBlock[] {
                new OptionBlock(
                        Component.translatable("organellium.options.blocks.translucency").getString(),
                        new net.vulkanmod.config.option.Option<?>[] { translucentQuadAnalyzerOption(), leavesCullingOption() })
        };
    }

    /**
     * El ANALIZADOR NONE/STATIC/DYNAMIC del backend Vulkan. Medido: DYNAMIC cae de 100% a 20,7% de
     * las secciones => ~79% deja de gastar uno de los 15 slots de re-sort por frame. El getter lee el
     * valor EFECTIVO del json del jugador; el system property lo pisa solo en desarrollo. (^-^)
     */
    private static net.vulkanmod.config.option.Option<Boolean> translucentQuadAnalyzerOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.translucent_quad_analyzer.name"),
                v -> Organellium.options().performance.useTranslucentQuadAnalyzer = v,
                () -> Organellium.options().performance.useTranslucentQuadAnalyzer)
                .setTooltip(Component.translatable("organellium.options.translucent_quad_analyzer.tooltip"));
    }

    /**
     * [DELTA] (2026-10-29) Culling interno de hojas en modo FANCY (opt-in). En FAST siempre es
     * agresivo. (^-^)
     */
    private static net.vulkanmod.config.option.Option<Boolean> leavesCullingOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.leaves_culling.name"),
                v -> Organellium.options().quality.leavesCulling = v,
                () -> Organellium.options().quality.leavesCulling)
                .setTooltip(Component.translatable("organellium.options.leaves_culling.tooltip"));
    }

    /**
     * [DELTA] (2026-10-30) LAS PERILLAS DE LA NIEBLA (docs/plans/niebla-gpu.md).
     *
     * <p>Viven en su propia clase ({@code team.visceral.organellium.render.fog.NieblaOpciones}) y no
     * aqui: esta clase tiene un {@code static} que LEE el archivo del jugador al cargarse, asi que
     * sus perillas no se pueden construir en un test (NPE) => un fallo del menu seria invisible
     * hasta que alguien abriera la pantalla de opciones en un cliente.</p>
     */
    public static OptionBlock[] nieblaBlocks() {
        return team.visceral.organellium.render.fog.NieblaOpciones.bloques();
    }

    /**
     * [DELTA] 2026-12-04 EL ALCANCE DE LA LUZ, DE VUELTA EN EL MENU UNICO.
     *
     * <p>Vivia en {@code OrganelliumGameOptionPages}, que la auditoria del playtest retiro: el menu
     * que se abre de verdad es este. El valor NO se guarda en {@code organellium-light.properties}
     * sino en el archivo del MOTOR ({@code organellium-engine.properties}), que es de donde lo lee
     * {@link VoxelOccupancyBuffer} al arrancar; si escribiera en el otro, el menu ensenaria un valor
     * y el motor usaria otro. Se aplica al REINICIAR (los shaders se compilan con el numero y el
     * atlas se dimensiona con el), y el tooltip lo dice. (o_-)</p>
     */
    private static net.vulkanmod.config.option.Option<CajaCalidad> boxOption() {
        CyclingOption<CajaCalidad> option = new CyclingOption<>(
                Component.translatable("organellium.options.lumina.box.name"),
                CajaCalidad.values(),
                v -> {
                    try {
                        EngineAutoConfig.writeUserValue(
                                VoxelOccupancyBuffer.CLAVE_CAJA, Integer.toString(v.secciones));
                    } catch (java.io.IOException e) {
                        Organellium.logger().error("[caja] no se pudo guardar el alcance de la luz", e);
                    }
                },
                () -> CajaCalidad.de(OrganelliumFlags.getInt(VoxelOccupancyBuffer.CLAVE_CAJA, 20)));
        option.setTranslator(CajaCalidad::getLocalizedName);
        option.setTooltip(Component.translatable("organellium.options.lumina.box.tooltip"));
        return option;
    }

    private static net.vulkanmod.config.option.Option<Boolean> engineOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.lumina.engine.name"),
                v -> settings.engine = v,
                LuminaConfig::engineEnabled)
                .setTooltip(Component.translatable("organellium.options.lumina.engine.tooltip"));
    }

    private static net.vulkanmod.config.option.Option<Integer> resolutionOption() {
        CyclingOption<Integer> option = new CyclingOption<>(
                Component.translatable("organellium.options.lumina.resolution.name"),
                new Integer[] { 1, 2, 4 },
                v -> settings.resolution = v,
                LuminaConfig::lightResolution);
        // Sin translator, `getDisplayedValue` (el texto del boton) revientaria con NPE.
        option.setTranslator(v -> Component.translatable(
                LuminaQuality.ofLattice(v).getLocalizedName().getString()));
        option.setTooltip(Component.translatable("organellium.options.lumina.resolution.tooltip"));
        return option;
    }

    private static net.vulkanmod.config.option.Option<Boolean> entityShadowsOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.lumina.entity_shadows.name"),
                v -> settings.entityShadows = v,
                LuminaConfig::entityShadowsEnabled)
                .setTooltip(Component.translatable("organellium.options.lumina.entity_shadows.tooltip"));
    }

    /**
     * [DELTA] S4-decies-nonies (2026-11-22) EL BLOOM DE LAS LUCES, con su nombre de jugador:
     * "Bloom 3D" (es un halo de VOLUMEN, no un difuminado de la imagen). Default ON.
     *
     * <p>Se aplica al REINICIAR, como el resto de la pagina: `OrganelliumBloom.ON` es un
     * `static final` que lee el archivo del jugador al cargar la clase (el contrato de esta
     * pantalla, ver la cabecera). El getter es `LuminaConfig.bloom3dEnabled()`, el MISMO que
     * lee el motor: una sola verdad. (o_-)</p>
     */
    private static net.vulkanmod.config.option.Option<Boolean> bloom3dOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.lumina.bloom3d.name"),
                v -> settings.bloom3d = v,
                LuminaConfig::bloom3dEnabled)
                .setTooltip(Component.translatable("organellium.options.lumina.bloom3d.tooltip"));
    }

    private static net.vulkanmod.config.option.Option<Boolean> blockShadowsOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.lumina.block_shadows.name"),
                v -> settings.blockShadows = v,
                LuminaConfig::blockShadowsEnabled)
                .setTooltip(Component.translatable("organellium.options.lumina.block_shadows.tooltip"));
    }

    /**
     * [DELTA] (2026-11-15) EL RADIO DE LA LUZ DINAMICA, del menu del camino GL a este.
     *
     * <p>El slider recorre INDICES de la escalera geometrica ({@code DynLightRadius.STEPS}): la
     * posicion del thumb es lineal en el indice y el RADIO resultante no lo es (8, 12, 16 ... 512),
     * porque cada escalon casi duplica el area iluminada. El formatter traduce indice -&gt; radio.
     * (⌒‿⌒)</p>
     */
    /**
     * [DELTA] S4-undecies (2026-11-22) **EL INTERRUPTOR QUE FALTABA: la luz dinamica.**
     *
     * <p>El General lo reporto jugando: "no me estaba funcionando la luz dinamica (ir con una
     * antorcha en la mano)". La pagina tenia el RADIO y el BRILLO pero no el ON/OFF: el flag vivia
     * solo en {@code config/organellium-engine.properties} con default OFF (landmine 102: un camino
     * que se enciende editando un archivo no existe). Ahora default ON y con boton.</p>
     *
     * <p>Se aplica al REINICIAR: {@code DynLightSource.ENABLED} es {@code static final} (el
     * contrato de esta pagina). El getter/setter van a {@code DynLightSource} para no tener dos
     * verdades. (o_-)</p>
     */
    private static net.vulkanmod.config.option.Option<Boolean> dynamicLightOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.dynamic_light.name"),
                team.visceral.organellium.render.chunk.DynLightSource::setDynamicLightEnabled,
                team.visceral.organellium.render.chunk.DynLightSource::dynamicLightEnabled)
                .setTooltip(Component.translatable("organellium.options.dynamic_light.tooltip"));
    }

    private static net.vulkanmod.config.option.Option<Integer> dynamicLightRadiusOption() {
        net.vulkanmod.config.option.RangeOption option = new net.vulkanmod.config.option.RangeOption(
                Component.translatable("organellium.options.dynamic_light_radius.name"),
                0, team.visceral.organellium.render.chunk.DynLightRadius.count() - 1, 1,
                index -> Component.translatable("organellium.options.dynamic_light_radius.value",
                        team.visceral.organellium.render.chunk.DynLightRadius.step(index)),
                index -> Organellium.options().quality.dynamicLightRadius =
                        team.visceral.organellium.render.chunk.DynLightRadius.step(index),
                () -> team.visceral.organellium.render.chunk.DynLightRadius.indexOf(
                        Organellium.options().quality.dynamicLightRadius));
        option.setTooltip(Component.translatable("organellium.options.dynamic_light_radius.tooltip"));
        return option;
    }

    /** [DELTA] (2026-11-15) El brillo del DIA (4 escalones; el 0 es vanilla). (o_-) */
    private static net.vulkanmod.config.option.Option<Integer> dayLuminosityOption() {
        net.vulkanmod.config.option.RangeOption option = new net.vulkanmod.config.option.RangeOption(
                Component.translatable("organellium.options.day_luminosity.name"),
                0, team.visceral.organellium.render.lighting.SkyLuminosity.count() - 1, 1,
                index -> Component.translatable(
                        team.visceral.organellium.render.lighting.SkyLuminosity.labelKey("day_luminosity", index)),
                index -> Organellium.options().quality.dayLuminosity = index,
                () -> team.visceral.organellium.render.lighting.SkyLuminosity.clampIndex(
                        Organellium.options().quality.dayLuminosity));
        option.setTooltip(Component.translatable("organellium.options.day_luminosity.tooltip"));
        return option;
    }

    /** [DELTA] (2026-11-15) El brillo de la NOCHE (4 escalones; el ultimo es negro puro). (o_-) */
    private static net.vulkanmod.config.option.Option<Integer> nightLuminosityOption() {
        net.vulkanmod.config.option.RangeOption option = new net.vulkanmod.config.option.RangeOption(
                Component.translatable("organellium.options.night_luminosity.name"),
                0, team.visceral.organellium.render.lighting.SkyLuminosity.count() - 1, 1,
                index -> Component.translatable(
                        team.visceral.organellium.render.lighting.SkyLuminosity.labelKey("night_luminosity", index)),
                index -> Organellium.options().quality.nightLuminosity = index,
                () -> team.visceral.organellium.render.lighting.SkyLuminosity.clampIndex(
                        Organellium.options().quality.nightLuminosity));
        option.setTooltip(Component.translatable("organellium.options.night_luminosity.tooltip"));
        return option;
    }
}
