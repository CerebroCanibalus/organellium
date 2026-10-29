// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.render.gui;

import net.minecraft.network.chat.Component;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.CyclingOption;
import net.vulkanmod.config.option.Option;
import net.vulkanmod.config.option.SwitchOption;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.glue.config.EngineSettings;

/**
 * [DELTA] (2026-10-29) LA PAGINA DE WORLDGEN, EN LA PANTALLA QUE SE ABRE DE VERDAD.
 *
 * <p><b>El bug que|reporto el General</b>: "en las pruebas no veo las opciones de worldgen en el
 * menu". No es un fallo nuevo: es un HUECO de la unificacion de opciones (U1). Con el backend
 * canonico Vulkan, {@code Opciones -> Video} abre la pantalla del VENDOR, y
 * {@link OrganelliumVendorMenu} rearma sus paginas por tema... pero solo arrastro LUMINA y
 * Rendimiento. La pagina de worldgen vivia (y sigue viviendo) en
 * {@code OrganelliumGameOptionPages.worldgen()}, que habla el modelo del CEREBRO
 * ({@code OptionImpl}/{@code OptionGroup}) y NO el del vendor ({@code Option}/{@code OptionBlock}),
 * asi que no se podia reusar: hay que re-expresarla.</p>
 *
 * <p><b>Por que es una clase aparte y no un metodo mas</b>: es el mismo contrato que
 * {@link LuminaVendorOptions} — un POJO ({@link EngineSettings}, el archivo
 * {@code config/organellium-engine.properties}) expuesto como {@code OptionBlock[]}, y persistido
 * por el "Apply" de la pantalla. Asi el menu y el motor leen la MISMA cosa, y el auto-tune del
 * primer arranque (que nunca reescribe un archivo existente) sigue siendo el dueno del valor
 * inicial.</p>
 *
 * <p><b>Todas se aplican al REINICIAR</b>: los flags del motor se leen en {@code static final}. La
 * pantalla del vendor no tiene concepto de "requires restart", asi que el aviso va en el tooltip de
 * cada opcion (el modelo del cerebro lo resolvia con {@code OptionFlag.REQUIRES_GAME_RESTART}).</p>
 */
public final class WorldgenVendorOptions {

    /** El estado vivo: se recarga del archivo cada vez que se abre la pantalla. (o_o) */
    private static EngineSettings settings = EngineSettings.load();

    private WorldgenVendorOptions() {
    }

    /** Lo llama el "Apply" de la entrada unificada del menu. (^-^) */
    public static void persistSettings() {
        settings.persist();
        Organellium.logger().info(
                "[Worldgen] cambios guardados en organellium-engine.properties (se aplican al reiniciar)");
    }

    /** El bloque de la pagina WORLDGEN, con las cinco perillas del motor. (^-^) */
    public static OptionBlock[] engineBlocks() {
        settings = EngineSettings.load();

        return new OptionBlock[] {
                new OptionBlock(
                        Component.translatable("organellium.options.pages.worldgen").getString(),
                        new Option<?>[] {
                                motorOption(),
                                parallelMotorOption(),
                                rustSurfaceOption(),
                                fastNoiseOption(),
                                smoothSendingOption()
                        })
        };
    }

    /**
     * MARX (CPU) o LENIN (GPU). Se guarda en {@code organellium.gpu} como {@code on}/{@code off}, que
     * es lo que el motor ya parsea; {@code auto} NO se escribe nunca desde aqui (la eleccion
     * automatica ocurre UNA vez, en el primer arranque). (o_-)
     */
    private static Option<EngineSettings.Motor> motorOption() {
        CyclingOption<EngineSettings.Motor> option = new CyclingOption<>(
                Component.translatable("organellium.options.worldgen.engine.name"),
                new EngineSettings.Motor[] { EngineSettings.Motor.MARX, EngineSettings.Motor.LENIN },
                v -> settings.engine = v,
                () -> settings.engine);

        // Sin translator el boton revienta con NPE al pintar; y los nombres son MARCA, no i18n. (o_o)
        option.setTranslator(v -> Component.literal(
                v == EngineSettings.Motor.LENIN ? "LENIN (GPU, experimental)" : "MARX (CPU)"));
        option.setTooltip(Component.translatable("organellium.options.worldgen.engine.tooltip"));
        return option;
    }

    /**
     * El motor paralelo de CPU. Solo tiene sentido con MARX: en LENIN el trabajo lo hace el device.
     * Se APAGA (gris) en vez de esconderse, para que se vea que existe y por que no aplica. (o_-)
     */
    private static Option<Boolean> parallelMotorOption() {
        SwitchOption option = new SwitchOption(
                Component.translatable("organellium.options.worldgen.motor.name"),
                v -> settings.motor = v,
                () -> settings.motor);

        option.setActivationFn(() -> settings.engine == EngineSettings.Motor.MARX);
        option.setTooltip(Component.translatable("organellium.options.worldgen.motor.tooltip"));
        return option;
    }

    private static Option<Boolean> rustSurfaceOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.worldgen.rust_surface.name"),
                v -> settings.rustSurface = v,
                () -> settings.rustSurface)
                .setTooltip(Component.translatable("organellium.options.worldgen.rust_surface.tooltip"));
    }

    private static Option<Boolean> fastNoiseOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.worldgen.fast_noise.name"),
                v -> settings.fastNoise = v,
                () -> settings.fastNoise)
                .setTooltip(Component.translatable("organellium.options.worldgen.fast_noise.tooltip"));
    }

    private static Option<Boolean> smoothSendingOption() {
        return new SwitchOption(
                Component.translatable("organellium.options.worldgen.smooth_sending.name"),
                v -> settings.smoothSending = v,
                () -> settings.smoothSending)
                .setTooltip(Component.translatable("organellium.options.worldgen.smooth_sending.tooltip"));
    }
}