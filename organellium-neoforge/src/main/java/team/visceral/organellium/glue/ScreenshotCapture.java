// [DELTA] Organellium (2026-10-19) - Module: neoforge
package team.visceral.organellium.glue;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;

/**
 * [DELTA] Capacidad de CAPTURA de pantalla, para el trabajo visual (pedido del General 2026-10-19).
 *
 * <p><b>Por que existe</b>: las mejoras visuales (Q-1 direccional del sol, color de luz, luz
 * dinamica, sombreado de modelo) se validan MIRANDO, y comparar "antes vs despues" exige que las
 * dos capturas sean <b>comparables</b>. Por eso el modo {@code screenshot} del autopilot fija
 * <b>hora y camara</b> con comandos vanilla antes de disparar (el mundo del harness tiene
 * {@code allowCommands=true}, verificado en {@code BenchmarkAutoPilot} linea 436) => misma seed,
 * misma hora, misma camara.</p>
 *
 * <p><b>Ojo con la ruta</b>: {@code Screenshot._grab} hace {@code new File(dir, "screenshots")} =>
 * el directorio que se le pasa es el <b>PADRE</b> y vanilla agrega {@code screenshots/} adentro. Se
 * pasa el padre tal cual en vez de reimplementar el writer: asi la captura sigue pasando por el
 * evento de NeoForge ({@code ScreenshotEvent}) y no rompe a los mods que lo escuchen.</p>
 *
 * <p><b>Hilo</b>: {@code Screenshot.grab} ya se encarga ({@code RenderSystem.recordRenderCall} si no
 * esta en el render thread), asi que se puede llamar desde el tick del cliente sin ceremonia.</p>
 *
 * <p><b>Nombre explicito, sin timestamp</b>: a diferencia de F2, el A/B visual necesita que
 * {@code L1-on.png} y {@code L1-off.png} CONVIVAN. El nombre lo elige quien llama. (o^_^o)</p>
 */
public final class ScreenshotCapture {

    /** Carpeta PADRE (vanilla agrega {@code screenshots/}). El harness la fija por request. */
    public static final String DIR_PROPERTY = "organellium.shot.dir";

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Shot");

    private static volatile File parentDir =
            new File(System.getProperty(DIR_PROPERTY, "organellium-shots"));

    private ScreenshotCapture() {
    }

    public static void setParentDir(File dir) {
        if (dir != null) {
            parentDir = dir;
        }
    }

    public static File parentDir() {
        return parentDir;
    }

    /** Ruta final del PNG (la que crea vanilla: {@code <parent>/screenshots/<name>.png}). */
    public static File resolve(String name) {
        return new File(new File(parentDir, "screenshots"), sanitize(name) + ".png");
    }

    /** Dispara una captura con nombre EXPLICITO. */
    public static void grab(String name) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getMainRenderTarget() == null) {
            LOGGER.warn("[Shot] sin cliente o sin render target: captura IGNORADA");
            return;
        }
        String safe = sanitize(name);
        File dir = parentDir;

        // [DELTA] (2026-10-29) EL DIRECTORIO SE CREA AQUI, y no en el harness. `Screenshot.grab`
        // escribe en `<padre>/screenshots/` y NO crea la carpeta: si el padre no existe de antes, la
        // captura falla con `NoSuchFileException` y el unico sintoma es un WARN de vanilla en un
        // IO-Worker. Medido: `ab_paisaje.bat` lo tapaba con un `mkdir` a mano, asi que el banco
        // automatizado funcionaba SOLO si alguien habia creado la carpeta antes. Esa es la razon de
        // "el test no funciona automatizado". (x_x)
        File shots = new File(dir, "screenshots");

        if (!shots.isDirectory() && !shots.mkdirs()) {
            LOGGER.warn("[Shot] no se pudo crear {}: la captura va a fallar", shots.getAbsolutePath());
        }

        // [DELTA] (2026-11-01) LA NIEBLA: la foto se difiere al pase (landmine 74: la captura de
        // aqui sale ANTES del clear pre-mano => su PNG NO tiene la niebla; ni la del modo de
        // depuracion). Con el pase activo se difiere y la tira el pase, justo despues de escribir
        // => el PNG es "lo que la niebla pinto". Sin niebla (o sin nivel) el camino de siempre.
        if (mc.level != null && team.visceral.organellium.render.fog.Niebla.pasActivo()
                && CapturaFase.pedir(safe)) {
            LOGGER.info("[Shot] {} => capture DESPUES de la niebla ({}), la tira el pase",
                    safe, resolve(safe).getAbsolutePath());
            return;
        }

        Screenshot.grab(dir, safe + ".png", mc.getMainRenderTarget(),
                msg -> LOGGER.info("[Shot] callback: {}", msg.getString()));
        LOGGER.info("[Shot] {} => {}", safe, resolve(safe).getAbsolutePath());
    }

    /** El nombre termina en un archivo: cualquier cosa rara se vuelve `_`. */
    private static String sanitize(String name) {
        if (name == null || name.isBlank()) {
            return "shot";
        }
        return name.trim().replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
