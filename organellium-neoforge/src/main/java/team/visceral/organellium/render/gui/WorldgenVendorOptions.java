// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.render.gui;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.vulkanmod.config.gui.OptionBlock;
import net.vulkanmod.config.option.CyclingOption;
import net.vulkanmod.config.option.Option;
import net.vulkanmod.config.option.RangeOption;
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
 *
 * <p><b>[DELTA] (2026-11-07) EL REFRESCO AL CAMBIAR DE MOTOR</b>: las opciones que dependen del
 * motor se quedaban como estaban al ciclar el selector. Dos causas, las dos arregladas aqui:
 * (1) el predicado leia {@code settings.engine}, que el {@code CyclingOption} NO toca hasta el
 * "Apply" (solo mueve {@code newValue}); ahora lee {@code motor.getNewValue()}, como hace el
 * vendor en {@code Options}; y (2) nadie llamaba a {@code updateActiveState()} al cambiar, asi que
 * el gris no se repintaba; ahora el selector tiene {@code setOnChange} y refresca a sus
 * dependientes (mismo patron que el modo de ventana del vendor). (^o^)</p>
 */
public final class WorldgenVendorOptions {

    /**
     * El estado vivo: se recarga del archivo cada vez que se abre la pantalla.
     *
     * <p>[DELTA] (2026-11-07) SE INICIALIZA PEREZOSO: con {@code = EngineSettings.load()} en el
     * campo, cargar la CLASE en un test JUnit reventaba ({@code FMLPaths.get()} es null fuera del
     * juego) y la puerta del refresco no podia ni construirse. (x_x)</p>
     */
    private static EngineSettings settings;

    private WorldgenVendorOptions() {
    }

    /** Lo llama el "Apply" de la entrada unificada del menu. (^-^) */
    public static void persistSettings() {
        if (settings == null) {
            settings = EngineSettings.load();
        }
        settings.persist();
        Organellium.logger().info(
                "[Worldgen] cambios guardados en organellium-engine.properties (se aplican al reiniciar)");
    }

    /** El bloque de la pagina WORLDGEN, con todas las perillas del motor. (^-^) */
    public static OptionBlock[] engineBlocks() {
        settings = EngineSettings.load();
        return build();
    }

    /**
     * [DELTA] (2026-11-07) La construccion con el estado INYECTADO. Existe por la puerta del
     * refresco: {@link #engineBlocks()} lee el archivo del jugador via {@code FMLPaths}, que en un
     * test JUnit no esta inicializado. El camino de produccion es el de arriba. (o_-)
     */
    static OptionBlock[] engineBlocks(EngineSettings estado) {
        settings = estado;
        return build();
    }

    private static OptionBlock[] build() {
        // [DELTA] (2026-12-18) DOS ESTADOS, NO TRES (decision del General): el motor de CPU (MARX)
        // se DESECHA. `motor` es el interruptor maestro de NUESTRO worldgen (GPU):
        //   ON  = nuestro generador (el coral, GPU/OpenCL), unico motor propio;
        //   OFF = no tocamos worldgen: vanilla o el mod que el jugador ponga (C2ME, etc.).
        // Sus dependientes leen SU valor pendiente (`newValue`), no el POJO, porque el POJO no
        // cambia hasta el "Apply". Se retiraron el selector MARX/LENIN, el "motor paralelo de
        // CPU", los hilos de MARX y las optimizaciones de CPU (rustSurface, fastNoise,
        // smoothSending): todo eso solo existia para el motor de CPU. (o_-)
        Option<Boolean> motor = motorOption();
        java.util.function.Supplier<Boolean> activo = () -> motor.getNewValue();

        Option<?> hilosLenin = hilosLeninOption(activo);
        Option<?> franja = biomasFranjaOption(activo);
        Option<?> dither = biomasDitherOption(activo);
        Option<?> corona = biomasCoronaOption(activo);
        Option<?> prof = oceanosProfundidadOption(activo);
        Option<?> trans = oceanosTransicionOption(activo);
        Option<?> locos = arbolesLocosOption(activo);

        // [DELTA] (2026-11-07) EL REFRESCO: al mover el interruptor se repinta el gris de TODAS las
        // dependientes. Va en `onChange` (se dispara al ciclar) y NO en el constructor: ahi los
        // widgets todavia no existen (`updateActiveState` hace `widget.setActive` y daria NPE).
        // El estado INICIAL ya lo aplica `OptionPage.updateOptionStates` al construir la lista. (o_-)
        Option<?>[] dependientes = { hilosLenin, franja, dither, corona, prof, trans, locos };
        motor.setOnChange(() -> {
            for (Option<?> o : dependientes) {
                o.updateActiveState();
            }
        });

        return new OptionBlock[] {
                new OptionBlock(
                        Component.translatable("organellium.options.blocks.worldgen_motor").getString(),
                        new Option<?>[] {
                                motor,
                                hilosLenin
                        }),
                new OptionBlock(
                        Component.translatable("organellium.options.blocks.worldgen_biomes").getString(),
                        new Option<?>[] { franja, dither, corona }),
                new OptionBlock(
                        Component.translatable("organellium.options.blocks.worldgen_oceans").getString(),
                        new Option<?>[] { prof, trans }),
                new OptionBlock(
                        Component.translatable("organellium.options.blocks.worldgen_exp").getString(),
                        new Option<?>[] { locos })
        };
    }

    /** La etiqueta roja de "esto queda clavado al mundo" (misma clave que la pagina del cerebro). */
    private static net.minecraft.network.chat.MutableComponent avisoMundo() {
        return Component.translatable("organellium.options.worldgen.bloqueado")
                .withStyle(ChatFormatting.RED);
    }

    /**
     * EL INTERRUPTOR MAESTRO: NUESTRO WORLDGEN (GPU) ON/OFF. Se guarda en {@code organellium.motor.enabled}.
     *
     * <p>[DELTA] (2026-12-18) Ya no hay eleccion de motor (el de CPU se retiro): ON es nuestro
     * generador en la GPU; OFF deja el worldgen en manos de vanilla o de cualquier otro mod
     * (C2ME, etc.) y se aplica al reiniciar. (o_-)</p>
     */
    private static Option<Boolean> motorOption() {
        SwitchOption option = new SwitchOption(
                Component.translatable("organellium.options.worldgen.motor.name"),
                v -> settings.motor = v,
                () -> settings.motor);
        option.setTooltip(Component.translatable("organellium.options.worldgen.motor.tooltip"));
        return option;
    }

    /** Hilos propios del driver. 0 = automatico. (o_-) */
    private static Option<Integer> hilosLeninOption(java.util.function.Supplier<Boolean> activo) {
        RangeOption option = new RangeOption(
                Component.translatable("organellium.options.worldgen.hilos_lenin.name"),
                0, 32, 1,
                v -> Component.literal(String.valueOf(v)),
                v -> settings.hilosLenin = v,
                () -> settings.hilosLenin);

        option.setActivationFn(activo);
        option.setTooltip(Component.translatable("organellium.options.worldgen.hilos_lenin.tooltip"));
        return option;
    }

    // --- Mejoras visuales del worldgen: son de LENIN (las aplica el coral). CAMBIAN EL MUNDO. ---

    private static Option<Integer> biomasFranjaOption(java.util.function.Supplier<Boolean> activo) {
        RangeOption option = new RangeOption(
                Component.translatable("organellium.options.worldgen.biomas_franja.name"),
                0, 16, 1,
                v -> Component.literal(String.valueOf(v)),
                v -> settings.biomasFranja = v,
                () -> settings.biomasFranja);

        option.setActivationFn(activo);
        option.setTooltip(avisoMundo().copy().append("\n\n")
                .append(Component.translatable("organellium.options.worldgen.biomas_franja.tooltip")));
        return option;
    }

    private static Option<Boolean> biomasDitherOption(java.util.function.Supplier<Boolean> activo) {
        SwitchOption option = new SwitchOption(
                Component.translatable("organellium.options.worldgen.biomas_dither.name"),
                v -> settings.biomasDither = v,
                () -> settings.biomasDither);

        option.setActivationFn(activo);
        option.setTooltip(avisoMundo().copy().append("\n\n")
                .append(Component.translatable("organellium.options.worldgen.biomas_dither.tooltip")));
        return option;
    }

    private static Option<Boolean> biomasCoronaOption(java.util.function.Supplier<Boolean> activo) {
        SwitchOption option = new SwitchOption(
                Component.translatable("organellium.options.worldgen.biomas_corona.name"),
                v -> settings.biomasCorona = v,
                () -> settings.biomasCorona);

        option.setActivationFn(activo);
        option.setTooltip(avisoMundo().copy().append("\n\n")
                .append(Component.translatable("organellium.options.worldgen.biomas_corona.tooltip")));
        return option;
    }

    private static Option<Integer> oceanosProfundidadOption(java.util.function.Supplier<Boolean> activo) {
        RangeOption option = new RangeOption(
                Component.translatable("organellium.options.worldgen.oceanos_profundidad.name"),
                0, 24, 1,
                v -> Component.literal(String.valueOf(v)),
                v -> settings.oceanosProfundidad = v,
                () -> settings.oceanosProfundidad);

        option.setActivationFn(activo);
        option.setTooltip(avisoMundo().copy().append("\n\n")
                .append(Component.translatable("organellium.options.worldgen.oceanos_profundidad.tooltip")));
        return option;
    }

    private static Option<Integer> oceanosTransicionOption(java.util.function.Supplier<Boolean> activo) {
        RangeOption option = new RangeOption(
                Component.translatable("organellium.options.worldgen.oceanos_transicion.name"),
                8, 128, 8,
                v -> Component.literal(String.valueOf(v)),
                v -> settings.oceanosTransicion = v,
                () -> settings.oceanosTransicion);

        option.setActivationFn(activo);
        option.setTooltip(avisoMundo().copy().append("\n\n")
                .append(Component.translatable("organellium.options.worldgen.oceanos_transicion.tooltip")));
        return option;
    }

    /**
     * [DELTA] (2026-11-07) LOS ARBOLES "GRACIOSOS" (LENIN): la forma vieja, la que estiraba la copa
     * con el tronco. La pidio un jugador porque le hacia gracia. APAGADA por defecto: la forma
     * buena es la copa anclada al tronco real. Ver {@code ArbolGenerador.FORMA_LOCA}. (mu_mu)
     */
    private static Option<Boolean> arbolesLocosOption(java.util.function.Supplier<Boolean> activo) {
        SwitchOption option = new SwitchOption(
                Component.translatable("organellium.options.worldgen.arboles_locos.name"),
                v -> settings.arbolesLocos = v,
                () -> settings.arbolesLocos);

        option.setActivationFn(activo);
        option.setTooltip(Component.translatable("organellium.options.worldgen.arboles_locos.tooltip"));
        return option;
    }
}
