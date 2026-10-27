// [DELTA] Organellium (2026-10-22) - La paleta de la interfaz es NUESTRA: cavidad oscura y sangre.
// Antes: un unico acento rosa de Embeddium (0xFFCF7CB6) y bordes grises (0xFFAAAAAA) repartidos a mano.
package team.visceral.organellium.render.gui;

/**
 * La paleta de la pantalla de opciones. Es la MISMA que la de la pantalla de carga (cavidad + sangre),
 * para que el mod se vea como una sola cosa y no como dos.
 *
 * REGLA: los widgets NO llevan literales de color; todo sale de aqui. Asi el tema se cambia en un
 * fichero y no en diez. (o_o)
 */
public class DefaultColors {

    /** El acento (pestana seleccionada, casilla marcada, marca de agua). Era el rosa de Embeddium. (^_^) */
    public static final int ELEMENT_ACTIVATED = 0xFFDC4A3C;

    /** El borde de los paneles: una vena, no una linea gris. (u_u) */
    public static final int BORDER = 0xFF7A1216;

    /** El fondo de un panel: cavidad, casi negro con rojo podrido. (o_o) */
    public static final int PANEL = 0xE00C0203;

    /** La cavidad OPACA: el mismo tono sin transparencia, para las capas que se mezclan con alfa. (..) */
    public static final int CAVITY = 0xFF0C0203;

    /** Panel que deja ver lo de detras (buscador sin foco, filas de la lista). (..) */
    public static final int PANEL_SOFT = 0x90080203;

    /** Texto secundario, desactivado, y el pulgar de las barras: hueso sucio. (￣ε￣＠) */
    public static final int TEXT_DIM = 0xFFA8898A;

    /** La parte "llena" de un deslizador y los acentos claros. (^-^) */
    public static final int BONE = 0xFFE8D0C6;

    /** La pista vacia de un medidor: cavidad con un resto de sangre seca. (u_u) */
    public static final int TRACK_EMPTY = 0xFF2A0709;
}
