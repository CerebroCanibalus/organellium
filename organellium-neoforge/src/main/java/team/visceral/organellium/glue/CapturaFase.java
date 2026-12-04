// [DELTA] (2026-11-01) - Module: neoforge
//
// LA CAPTURA **DESPUES** DE LA NIEBLA (docs/plans/multipass.md, landmine 74).
//
// QUE ES: el mecanismo para que el banco pueda VER la niebla.
//
// POR QUE HACE FALTA (landmine 74, MEDIDO 01-11): la captura del banco sale **antes** del pase
// de la niebla => su PNG **no contiene la niebla** (prueba: con la niebla OFF el terreno lejano
// sale LAVADO y con la niebla ON sale VERDE OSCURO). Y como el PNG es anterior al pase, tampoco
// se ven los **modos de depuracion** (1/2/3). O sea: el banco, tal como estaba, **no puede
// juzgar la niebla** (juzga el resto del frame).
//
// COMO SE ARREGLA: la captura se PIDE como antes (desde el tick), pero no se tira ahi: se queda
// PENDIENTE y la tira el propio pase de niebla, **justo despues** de escribir (que es cuando la
// imagen ya tiene la niebla). La imagen que se lee es la MISTA en la que escribio el pase (el
// attachment de color del mundo), asi que el PNG es "lo que la niebla pinto".
//
// EL RIESGO Y EL ANTIFIRAS: si el pase no corre (no hay mundo, o la niebla esta apagada), la
// captura se quedaria colgada => por eso el pedido SOLO se difiere cuando hay nivel Y la niebla
// esta activa; en cualquier otro caso se usa el camino viejo (inmediato). Ademas, si llega otro
// pedido mientras hay uno pendiente, el PENDIENTE se tira por el camino viejo (no se pierde nada).
package team.visceral.organellium.glue;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;

/**
 * [DELTA] (2026-11-01) La captura que se tira DESPUES del pase de niebla.
 */
public final class CapturaFase {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Shot");

    /** El nombre de la captura pendiente (null = no hay ninguna). */
    private static volatile String pendiente;

    private CapturaFase() {
    }

    /**
     * [DELTA] (2026-11-01) Pide la captura: se tira cuando el pase de niebla haya escrito.
     *
     * @return true si se ha DIFERIDO (la tira el pase); false si no (tira el llamante).
     */
    public static boolean pedir(String nombre) {
        String anterior = pendiente;
        pendiente = nombre;
        if (anterior != null) {
            // [DELTA] (2026-11-01) Ya habia una pendiente: esa se tira YA (por el camino viejo) para
            // no perderla (una captura que se queda colgada es una captura que no existe).
            pendiente = null;
            LOGGER.warn("[Shot] habia una captura pendiente ({}): se tira ahora", anterior);
            return false;
        }
        return true;
    }

    /** El nombre pendiente (para diagnostico). */
    public static String pendiente() {
        return pendiente;
    }

    /**
     * [DELTA] (2026-11-01) La tira el pase de niebla, justo despues de escribir.
     *
     * <p>Se hace aqui (y no en el tick) porque es el UNICO punto donde la imagen ya tiene la
     * niebla: el pase escribe en el attachment de color del mundo y la foto lo lee.</p>
     */
    public static void disparar() {
        String nombre = pendiente;
        if (nombre == null) {
            return;
        }
        pendiente = null;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.getMainRenderTarget() == null) {
                LOGGER.warn("[Shot] sin cliente o sin render target: captura IGNORADA");
                return;
            }
            File destino = ScreenshotCapture.resolve(nombre);
            File padre = destino.getParentFile();
            if (padre != null && !padre.isDirectory() && !padre.mkdirs()) {
                LOGGER.warn("[Shot] no se pudo crear {}: la captura va a fallar", padre.getAbsolutePath());
            }
            // [DELTA] (2026-11-01) El `takeScreenshot` de vanilla, que el vendor sobreescribe con
            // el readback de Vulkan (y hace el flush de los comandos => el pixel es el de YA).
            NativeImage img = Screenshot.takeScreenshot(mc.getMainRenderTarget());
            try {
                img.writeToFile(destino.toPath());
                LOGGER.info("[Shot] (despues de la niebla) {} => {}", nombre, destino.getAbsolutePath());
            } finally {
                img.close();
            }
        } catch (Throwable t) {
            LOGGER.error("[Shot] la captura despues de la niebla fallo", t);
        }
    }
}
