// [DELTA]
package team.visceral.organellium.glue.config;

/**
 * [DELTA] P8-ter (2026-10-21): LOS FLAGS DEL JUEGO, EN UN SOLO LUGAR.
 *
 * <p><b>POR QUE ESTA CLASE</b>: los flags de Organellium llegaban de dos maneras y las dos fallaban:
 * <ul>
 *   <li>el <b>-D</b> (system property): el camino natural, pero el que usan los scripts de prueba lo
 *       pasan por <b>Gradle</b>, y el <b>CACHE DE CONFIGURACION de Gradle</b> puede reusar una
 *       configuracion vieja =&gt; el cliente recibe el valor de la corrida que creo la cache
 *       (medido el 2026-10-21: {@code -Dorganellium.light.shadow.lattice=2} llego como 1, y el
 *       A/B "sombra OFF" pudo no apagar la sombra =&gt; una medicion que miente);</li>
 *   <li>el <b>archivo del jugador</b> ({@code config/organellium-engine.properties}): lo escribe el
 *       juego y lo puede editar el jugador, pero solo lo leian cuatro flags del worldgen.</li>
 * </ul>
 * ⇒ Los flags se leen de <b>las dos fuentes</b>: el <b>-D explicito MANDA</b> (es el contrato del
 * archivo) y, si no hay -D, el <b>archivo</b> manda. Asi el instrumento de pruebas (que escribe el
 * archivo) es INMUNE al cache de Gradle, y el jugador puede tocar el archivo.</p>
 *
 * <p><b>CUANDO SE LEE</b>: en el arranque (los flags se leen en campos estaticos). El archivo se lee
 * con {@link EngineAutoConfig#readUserValue(String)}, que usa {@code FMLPaths.CONFIGDIR} =&gt; solo es
 * valido cuando el juego ya arranco (no en el inicializador estatico de una clase que se cargue antes).</p>
 */
public final class OrganelliumFlags {

    private OrganelliumFlags() {
    }

    /**
     * El valor de un flag: el <b>-D explicito</b> si esta, si no el <b>archivo del jugador</b>, si no
     * {@code null} (=> el default del codigo).
     */
    public static String get(String key) {
        String v = System.getProperty(key);
        if (v != null) {
            return v;
        }
        try {
            return EngineAutoConfig.readUserValue(key);
        } catch (Throwable t) {
            return null;                    // el archivo no esta (o todavia no) => el default manda
        }
    }

    /** El flag como booleano (el default es {@code false}). */
    public static boolean getBoolean(String key, boolean defaultValue) {
        String v = get(key);
        if (v == null) {
            return defaultValue;
        }
        String t = v.trim();
        if (t.isEmpty()) {
            return defaultValue;
        }
        return "true".equalsIgnoreCase(t) || "1".equals(t) || "yes".equalsIgnoreCase(t);
    }

    /** El flag como entero (el default es {@code defaultValue}). */
    public static int getInt(String key, int defaultValue) {
        String v = get(key);
        if (v == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * [DELTA] LUMINA 2.0 (2026-11-19) EL FLAG CON DECIMALES.
     *
     * <p>Los de color son perillas continuas (una saturacion de 1,25 no se puede decir con un entero
     * sin inventar una escala). Acepta tambien la coma decimal: el archivo del jugador lo escribe a
     * mano y en español se escribe con coma. Sin valor, o con basura, manda el default. (o_-)</p>
     */
    public static float getFloat(String key, float defaultValue) {
        String v = get(key);
        if (v == null) {
            return defaultValue;
        }
        try {
            return Float.parseFloat(v.trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
