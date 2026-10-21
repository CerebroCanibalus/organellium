// [DELTA] P7 (2026-10-20): LA PRUEBA DE LUZ AUTONOMA (la escena, la foto y la salida).
//
// POR QUE EXISTE (y por que NO se usa el arnés): el arnés de worldgen y la prueba de luz se pisaban
// el mismo directorio de juego: el arnés escribia su `benchmark-request.txt` ahi, el cliente lo leia
// (o lo encontra borrado, segun el dia) y la corrida acababa siendo un pregen sin emisores, que no
// prueba NADA de la luz (medido el 2026-10-20 dos veces). Ademas, el mundo copiado a mano quedo
// CORRUPTO (copiado en caliente: 17 archivos, 1,6 MB).
//
// QUE HACE ESTA CLASE (todo por system properties, sin archivos compartidos):
//   -Dorg.world=<mundo>      => abre ese mundo (o lo crea si no existe) al arrancar.
//   -Dorg.lightScene=1       => cuando el mundo esta listo, monta la ESCENA (una sala con una
//                                antorcha, un muro que la separa y un pilar) a medianoche, espera a que
//                                la luz se asiente, toma una FOTO y sale.
//
// POR QUE LA ESCENA ES LA PRUEBA: el lado de la antorcha tiene que verse ILUMINADO y CON COLOR
// (naranja), el otro lado del muro tiene que verse OSCURO (la sombra) y el pilar tiene que proyectar
// su sombra en el suelo. Si eso se ve, el near tier (la luz de bloques con color y su oclusion) esta
// vivo; si el lado del muro tambien se ve iluminado, la oclusion no esta.
//
// LA FOTO: la API de vanilla (`Screenshot.grab`) la deja en `<gameDir>/screenshots/`.
//
// OJO: esto NO toca nada del mundo del General (el directorio de juego se pasa por
// -Dorg.gameDir=...).
package team.visceral.organellium.glue;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.vulkanmod.Initializer;

/**
 * [DELTA] P7 (2026-10-20): la prueba de luz autonoma.
 *
 * @see <a href="file:../../../../../../../../org/Modding/Neoforge/organellium/AGENTS.md">AGENTS.md</a>
 */
// [DELTA] P7 (2026-10-20): EL BUS. Los eventos DE CLIENTE (ScreenEvent, ClientTickEvent) en NeoForge
// 21.1 van en el bus GAME (es el mismo patron que `SunsetProbe`): con el bus MOD el mod NO ARRANCA
// ("This bus only accepts subclasses of IModBusEvent" => el mod se cae al cargar, medido el
// 2026-10-20: 15 minutos de corrida perdidos en un crash de arranque).
@EventBusSubscriber(modid = team.visceral.organellium.Organellium.MODID, value = Dist.CLIENT,
        bus = EventBusSubscriber.Bus.GAME)
public final class LightTestRunner {

    /** El mundo que se abre (-Dorg.world). */
    private static final String WORLD = System.getProperty("org.world", "");
    /**
     * [DELTA] P8-bis (2026-10-21): EL MODO DE LA ESCENA.
     *
     * <p>{@code -Dorg.lightScene=1} = la escena de siempre (la sala con la antorcha, el muro y el
     * pilar). {@code -Dorg.lightScene=mob} = la escena CON LA ZOMBI (la de la sombra de las
     * entidades): la misma sala, mas un glowstone al norte (la fuente, POR ENCIMA del mob) y la
     * zombi encerrada en una jaula de barriers, CONGELADA ({@code NoAI}) para que su sombra no se
     * mueva.</p>
     *
     * <p>POR QUE UN MODO Y NO UN flag: la fuente de la zombi tiene que estar donde la sombra caiga
     * en el suelo (con la antorcha a la altura de los pies del mob, la luz le llegaba DE ABAJO y la
     * sombra se proyectaba hacia arriba, flotando: medido el 2026-10-21).</p>
     */
    private static final String SCENE_MODE = System.getProperty("org.lightScene", "").trim().toLowerCase();
    /** La escena + la foto (-Dorg.lightScene=1). */
    private static final boolean SCENE = flag("org.lightScene")
            || "mob".equals(SCENE_MODE) || "zombi".equals(SCENE_MODE) || "eshadow".equals(SCENE_MODE);

    /**
     * [DELTA] P7 (2026-10-20): LEE UN FLAG QUE ACEPTA "1" Y "true".
     *
     * <p>POR QUE NO {@code Boolean.getBoolean}: ese metodo SOLO acepta "true" (case-insensitive) =>
     * {@code -Dorg.lightScene=1} daba FALSE => la escena NUNCA se montaba (medido el 2026-10-20: el
     * log decía "escena=false" con el -D puesto).
     */
    private static boolean flag(String name) {
        String v = System.getProperty(name);
        if (v == null) {
            return false;
        }
        v = v.trim();
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v);
    }

    /** Ticks que se espera a que el mundo este listo. */
    private static final int WORLD_LOAD_GATE_TICKS = 40;
    /** Ticks que se espera DESPUES de la escena (la luz tiene que hornearse y asentarse). */
    private static final int SETTLE_TICKS = 140;

    private static int loadTicks;
    private static int settleTicks = -1;
    private static boolean worldOpened;
    private static boolean sceneSent;
    private static boolean shotTaken;
    private static boolean sceneReady;

    // [DELTA] P7 (2026-10-20): PRUEBA DE VIDA DE LAS PROPS. Sin esta linea no se distingue
    // "las props no llegaron al cliente" de "el hook no dispara" (las dos me costaron una corrida
    // cada una: `JavaExec` no hereda las system properties del daemon de Gradle).
    static {
        Initializer.LOGGER.info("[LightTest] props: world='{}' escena={}", WORLD, SCENE);
    }

    private LightTestRunner() {
    }

    /**
     * [DELTA] P7: el cliente MOD DEV arranca en el MENU. Sin esto, la prueba de luz necesita un
     * clic humano y no se puede automatizar.
     */
    @SubscribeEvent
    public static void onScreenInit(ScreenEvent.Init.Post event) {
        if (WORLD.isBlank() || worldOpened) {
            return;
        }
        if (!(event.getScreen() instanceof net.minecraft.client.gui.screens.TitleScreen)) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null) {
            worldOpened = true;
            return;
        }
        try {
            if (mc.getLevelSource().levelExists(WORLD)) {
                mc.createWorldOpenFlows().openWorld(WORLD, () -> {
                });
                Initializer.LOGGER.info("[LightTest] mundo abierto: {}", WORLD);
            } else {
                // No existe: se CREA (el mundo del arnés: semilla 1024, preset NORMAL). Crearlo es
                // mejor que copiar el de otra sesion (copiado en caliente sale corrupto: medido).
                LevelSettings settings = new LevelSettings(WORLD, GameType.CREATIVE, false,
                        Difficulty.PEACEFUL, true, new GameRules(), WorldDataConfiguration.DEFAULT);
                var messageScreen = new GenericMessageScreen(
                        Component.literal("Creando el mundo de la prueba de luz..."));
                mc.forceSetScreen(messageScreen);
                mc.createWorldOpenFlows().createFreshLevel(settings.levelName(), settings,
                        new WorldOptions(1024, true, false), registry ->
                                registry.registryOrThrow(Registries.WORLD_PRESET)
                                        .getHolderOrThrow(WorldPresets.NORMAL).value()
                                        .createWorldDimensions(),
                        messageScreen);
                Initializer.LOGGER.info("[LightTest] mundo creado: {}", WORLD);
            }
            worldOpened = true;
        } catch (Throwable t) {
            Initializer.LOGGER.error("[LightTest] no pude abrir/crear el mundo '{}'", WORLD, t);
        }
    }

    /** [DELTA] P7: la escena, la espera y la foto. */
    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (!SCENE || shotTaken) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (loadTicks++ < WORLD_LOAD_GATE_TICKS) {
            return;
        }
        if (!sceneSent) {
            sceneSent = true;
            sendScene(mc);
            settleTicks = 0;
            return;
        }
        if (settleTicks++ < SETTLE_TICKS) {
            return;
        }
        // [DELTA] P7: NO se toma ninguna foto y NO se sale: el General mira el juego (la foto con
        // `Screenshot.grab` dependia del render target del backend Vulkan y no era de fiar; y lo que
        // hace falta es que el General LO VEA, no que yo lo mire).
        // Lo que si se hace es un resumen en el log (los numeros que dicen si el near tier tiene
        // materia prima) y avisar que la escena esta lista.
        if (!sceneReady) {
            sceneReady = true;
            Initializer.LOGGER.info("[LightTest] ESCENA LISTA (antorcha en -6,100,0; muro en x=10; "
                    + "pilar en -5,100,0; camara en 0,106,18 mirando al norte). La luz que hay que ver: "
                    + "el lado de la antorcha iluminado y NARANJA, el otro lado del muro OSCURO.");
        }
    }

    /**
     * [DELTA] P7: LA ESCENA (la misma del comando `/organellium light scene`, pero por comandos
     * vanilla para que la pueda correr el cliente sin el comando del mod).
     */
    private static void sendScene(Minecraft mc) {
        if (mc.player == null || mc.player.connection == null) {
            return;
        }
        // [DELTA] P8-bis (2026-10-21): LA ESCENA CON LA ZOMBI (la de la sombra de las entidades).
        //
        // QUE HAY QUE VER: la zombi (con los brazos extendidos) y SU SOMBRA en el suelo, en el lado
        // OPUESTO al glowstone (la sombra va en contra de la luz) y con la FORMA del modelo (el
        // cuerpo, la cabeza y el brazo), no un rectangulo.
        //
        // POR QUE ESTA GEOMETRIA (medido el 2026-10-21):
        //  - el glowstone va en (0,102,0), al NORTE y a la ALTURA DEL PECHO del mob => la luz le
        //    llega de arriba => la sombra CAE al suelo (hacia el sur, hacia la camara). Con la
        //    antorcha a la altura de los pies, la luz venia de abajo => la sombra subia y flotaba.
        //  - la antorcha VIEJA (de las corridas anteriores, que queda en el mundo) le gana al
        //    glowstone como emisor dominante (nivel 14 a distancia 2 contra nivel 15 a distancia 4)
        //    => la sombra apuntaria hacia la antorcha => hay que BORRARLA.
        //  - la jaula de barriers es TRANSPARENTE (la silueta se ve) y abierta por el norte (entra
        //    la luz) y el mob va CONGELADO (NoAI) para que la sombra no se mueva.
        if ("mob".equals(SCENE_MODE) || "zombi".equals(SCENE_MODE) || "eshadow".equals(SCENE_MODE)) {
            String[] mobCmds = {
                    // La camara: al sur, mirando al norte y hacia abajo => la zombi y su sombra.
                    "tp @s 0 104 11 180 16",
                    "gamemode spectator",
                    "difficulty normal",
                    "gamerule doMobSpawning false",
                    // La sala.
                    "fill -10 99 -10 10 109 10 stone",
                    "fill -10 100 -10 10 109 10 air",
                    "fill 10 99 -10 10 103 10 stone",
                    "fill -5 100 0 -5 103 0 stone",
                    // LA FUENTE: el glowstone al norte (y se borra la antorcha vieja, que si no gana).
                    "setblock 0 100 2 air",
                    "setblock 0 102 0 minecraft:glowstone",
                    // La jaula de barriers (transparentes) y la zombi congelada.
                    "kill @e[type=zombie]",
                    "fill -1 100 3 1 100 5 barrier",
                    "fill -1 101 3 -1 102 5 barrier",
                    "fill 1 101 3 1 102 5 barrier",
                    "fill -1 101 5 1 102 5 barrier",
                    "summon minecraft:zombie 0 101 4",
                    "data merge entity @e[type=zombie,limit=1] {NoAI:1b}",
                    "time set midnight",
                    "gamerule doDaylightCycle false",
            };
            for (String c : mobCmds) {
                mc.player.connection.sendCommand(c);
            }
            Initializer.LOGGER.info("[LightTest] escena de la ZOMBI montada ({} comandos): glowstone en "
                    + "0,102,0; zombi congelada en 0,101,4; camara en 0,104,11 mirando al norte. "
                    + "LO QUE HAY QUE VER: la sombra de la zombi en el suelo, hacia el sur, con la "
                    + "FORMA de su modelo.", mobCmds.length);
            return;
        }
        // La camara: desde arriba y al sur, mirando al norte y hacia abajo => se ve la sala entera:
        // el lado de la antorcha (x<0) iluminado, el pilar con su sombra, y el muro (x=10) tapando
        // la luz de la otra mitad.
        String[] cmds = {
                "tp @s 0 106 18 180 18",
                "fill -10 99 -10 10 109 10 stone",
                "fill -10 100 -10 10 109 10 air",
                "fill 10 99 -10 10 103 10 stone",
                "fill -5 100 0 -5 103 0 stone",
                "setblock -6 100 0 minecraft:torch",
                "time set midnight",
                "gamerule doDaylightCycle false",
        };
        for (String c : cmds) {
            mc.player.connection.sendCommand(c);
        }
        Initializer.LOGGER.info("[LightTest] escena montada ({} comandos)", cmds.length);
    }
}
