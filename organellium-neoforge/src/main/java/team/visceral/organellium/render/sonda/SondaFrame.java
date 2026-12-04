// [DELTA] (2026-10-31) - Module: neoforge
//
// LA SONDA DEL FRAME: cuantos render passes, cuantas interrupciones y quantas COPIAS.
//
// POR QUE (docs/plans/multipass.md, escalon 0): el render de Vulkan dibuja el mundo entero en UN
// render pass LARGO que se rompe varias veces (el material buffer, la captura de depth/TAA y la
// niebla), y cada interrupcion que tiene que LEER el mundo se trae una COPIA de pantalla
// completa (~16,6 MB/frame a 1080p con la niebla). Hasta ahora NO habia ningun numero: "el render
// hace copias" era una OPINION. Esta sonda lo convierte en un DATO.
//
// QUE PUBLICA (una linea cada N frames, con el flag):
//   [render] passes=12 anidados=1 cierres=12 copias=2 (color=1 depth=1) bytes=16646144
//
//   passes  = render passes ABIERTOS en el frame
//   anidados= render passes abiertos CUANDO YA HABIA UNO ABIERTO (deberia ser 0: es el symptom
//             del pass anidado, ver el bug abierto de docs/plans/multipass.md 1.3)
//   cierres = render passes CERRADOS en el frame
//   copias  = copias de pantalla completa (vkCmdCopyImage) del frame, y DE QUE (color/depth)
//   bytes   = los bytes copiados
//
// EL COSTE: con el flag APAGADO, `ON` es `static final` => el JIT pliega la rama y el codigo
// compilado NO tiene el contador (el mismo truco que `Sondas.ON` en el worldgen).
package team.visceral.organellium.render.sonda;

/**
 * [DELTA] (2026-10-31) La sonda del frame del render. Ver la cabecera del fichero.
 */
public final class SondaFrame {

    /**
     * [DELTA] (2026-10-31) Apagado por defecto. {@code static final} a proposito: el JIT pliega la
     * rama y el contador desaparece del codigo compilado. NO cambiar en runtime (o el JIT deja de
     * plegarlo y el coste se queda). (o_-)
     *
     * <p><b>EL LECTOR (no `Boolean.getBoolean`, no el `!"false".equalsIgnoreCase`)</b>: el primero
     * solo acepta {@code "true"} y el segundo trata CUALQUIER valor que no sea "false" como ON (con
     * el {@code "0"} del banco => sonda APAGADA en silencio, MEDIDO 31-10). Se usa el lector canonico
     * del repo ({@code OrganelliumFlags.getBoolean}): {@code "1"/"true"/"yes"} = ON, el resto = OFF
     * (y lee tambien el archivo del jugador, con el {@code -D} mandando).</p>
     */
    public static final boolean ON =
            team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean("organellium.sonda.frame", false);

    /** Cada cuantos frames se publica la linea (a 60 fps, ~1 s). */
    private static final int CADA = 60;

    private static int passes;
    private static int anidados;
    private static int cierres;
    private static int copias;
    private static int copiasColor;
    private static int copiasDepth;
    private static long bytes;
    private static int frame;

    private SondaFrame() {
    }

    /** Un render pass se ha abierto. */
    public static void paso() {
        passes++;
    }

    /**
     * Un render pass se ha abierto SIN cerrar el anterior: el pass ANIDADO (el bug abierto de
     * docs/plans/multipass.md 1.3). Con validacion de Vulkan encendida eso es
     * {@code VUID-vkCmdBeginRenderPass-01161}; sin ella es UB silencioso.
     */
    public static void anidado() {
        anidados++;
    }

    /** Un render pass se ha cerrado. */
    public static void cierre() {
        cierres++;
    }

    /** Una copia de pantalla completa. */
    public static void copia(long bytesCopiados) {
        copia(bytesCopiados, "?");
    }

    /**
     * [DELTA] (2026-10-31) Una copia de pantalla completa, DE QUE COLOR (la cuenta sin identity no
     * sirve: MEDIDO 31-10, los dos brazos del blend daban 2 copias y no se podia saber CUALES eran).
     *
     * @param que "color" (la del framebuffer) o "depth" (la del z-buffer)
     */
    public static void copia(long bytesCopiados, String que) {
        copias++;
        bytes += bytesCopiados;
        if ("color".equals(que)) {
            copiasColor++;
        } else if ("depth".equals(que)) {
            copiasDepth++;
        }
    }

    /**
     * Empieza el frame: se reinician los contadores. Lo llama el inicio del pass principal
     * ({@code DefaultMainPass.begin()}), que corre UNA vez por frame.
     */
    public static void nuevoFrame() {
        passes = 0;
        anidados = 0;
        cierres = 0;
        copias = 0;
        copiasColor = 0;
        copiasDepth = 0;
        bytes = 0;
        frame++;
    }

    /**
     * Publica la linea. Se llama al final del frame ({@code DefaultMainPass.end()}).
     *
     * <p>La linea sale cada {@link #CADA} frames: a 60 fps es ~1 s, y en un banco de 3 minutos
     * son ~180 lineas (legibles). Con el flag apagado, esto no se llama NUNCA.</p>
     */
    public static void publicar() {
        // [DELTA] (2026-10-31) Se publica en el frame 1 TAMBIEN (no solo cada 60): si la sesion es
        // corta (un banco), el frame 60 podria no llegar nunca y la sonda no publicaria NADA (lo que
        // paso en el primer banco: sin lineas `[render]`).
        if (!ON || (frame % CADA != 0 && frame != 1)) {
            return;
        }
        net.vulkanmod.Initializer.LOGGER.info(
                "[render] passes={} anidados={} cierres={} copias={} (color={} depth={}) bytes={}",
                passes, anidados, cierres, copias, copiasColor, copiasDepth, bytes);
    }
}
