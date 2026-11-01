// [DELTA] (2026-10-31) - Module: neoforge
//
// EL INTERRUPTOR DEL LOD, EN UN SOLO SITIO.
//
// POR QUE EXISTE: el LOD estaba repartido en CINCO `static final boolean` leidos de system
// properties en cinco ficheros distintos (`lod.enabled`, `lod.draw`, `lod.almacen`, `lod.carga`,
// `lod.chunks`). Sin un dueno, "encender el LOD" eran cinco `-D` y no habia forma de ponerlo en el
// menu: el jugador no tiene una consola. Ahora el MAESTRO es una opcion de la pagina Worldgen
// (`EngineSettings.KEY_LOD`, default APAGADO) y las properties siguen mandando para el A/B y los
// gametests.
//
// LA PRECEDENCIA (la regla, y la trampa): PROPERTY > MENU. Si la property esta puesta, manda ella,
// aunque diga lo contrario que el menu: es la via de desarrollo y de los A/B, y un A/B que no puede
// contradecir al archivo del jugador no es un A/B. Si NO esta puesta, manda el menu.
//
// Y EL MAESTRO NO ENCIENDE EL CAMINO VIEJO: `lod.enabled` (el productor de ALTURAS) y `lod.carga`
// (el cargador de chunks, que es el que producia los tirones medidos) siguen siendo de DESARROLLO y
// apagados por defecto. Encender el LOD en el menu enciende lo que dibuja (el anillo desde el
// almacen de voxels), no lo que se midio como malo. (x_x)
//
// OJO CON EL PATRON DE LECTURA: `Boolean.getBoolean("x")` SOLO acepta `"true"` (landmine 72), asi
// que un `-Dx=1` apagaria la bandera EN SILENCIO. Aqui se usa el patron del repo
// (`!"false".equalsIgnoreCase(...)`), que ademas deja `=1`/`=on` encendidos. (o_-)
package team.visceral.organellium.render.lod;

import team.visceral.organellium.glue.config.EngineSettings;

/**
 * El interruptor del LOD: la opcion del menu y las system properties de desarrollo. Ver la cabecera.
 */
public final class LodSwitch {

    /** [DELTA] (2026-10-31) EL MAESTRO: la opcion del menu (Worldgen -&gt; LOD experimental). (o_-) */
    public static final String FLAG_MAESTRO = "organellium.lod.enabled";

    /** [DELTA] (2026-10-31) Dibujar el anillo (por defecto: lo que diga el maestro). (o_-) */
    public static final String FLAG_DIBUJO = "organellium.lod.draw";

    /** [DELTA] (2026-10-31) Leer el anillo del ALMACEN de voxels (por defecto: el maestro). (o_-) */
    public static final String FLAG_ALMACEN = "organellium.lod.almacen";

    /** [DELTA] (2026-10-31) El cargador de chunks del LOD viejo: DESARROLLO, apagado. (o_-) */
    public static final String FLAG_CARGA = "organellium.lod.carga";

    /** [DELTA] (2026-10-31) El camino de ALTURAS: DESARROLLO, apagado. (o_-) */
    public static final String FLAG_CHUNKS = "organellium.lod.chunks";

    /**
     * [DELTA] (2026-10-31) La eleccion del MENU, cacheada: las banderas que la leen son
     * {@code static final} (se aplican al reiniciar, como el resto de la pagina), asi que leerla una
     * vez es lo correcto y evita un acceso al archivo por clase cargada. (o_-)
     */
    private static volatile Boolean menu;

    private LodSwitch() {
    }

    /** [DELTA] (2026-10-31) EL MAESTRO: hay LOD? (property &gt; menu, default APAGADO). (o_-) */
    public static boolean activo() {
        return efectivo(System.getProperty(FLAG_MAESTRO), menu());
    }

    /** [DELTA] (2026-10-31) Se dibuja el anillo? (property &gt; maestro). (o_-) */
    public static boolean dibujo() {
        return efectivo(System.getProperty(FLAG_DIBUJO), activo());
    }

    /** [DELTA] (2026-10-31) El anillo sale del ALMACEN? (property &gt; maestro). (o_-) */
    public static boolean almacen() {
        return efectivo(System.getProperty(FLAG_ALMACEN), activo());
    }

    /** [DELTA] (2026-10-31) El cargador de chunks del LOD viejo: SOLO por property. (o_-) */
    public static boolean carga() {
        return efectivo(System.getProperty(FLAG_CARGA), false);
    }

    /** [DELTA] (2026-10-31) El camino de alturas: SOLO por property. (o_-) */
    public static boolean chunks() {
        return efectivo(System.getProperty(FLAG_CHUNKS), false);
    }

    /** [DELTA] (2026-10-31) El LOD viejo de alturas (el productor): SOLO por property. (o_-) */
    public static boolean alturas() {
        return efectivo(System.getProperty(FLAG_MAESTRO), false);
    }

    /**
     * [DELTA] (2026-10-31) LA PRECEDENCIA, EN UNA LINEA: si hay property manda ella, si no el menu.
     *
     * <p>`package-private` a proposito: es la regla que hay que poder probar sin archivo, sin menu y
     * sin Minecraft (`LodSwitchTest`), y es donde vive el riesgo de esta clase. (o_-)</p>
     *
     * <p><b>QUE CUENTA COMO APAGADO:</b> `false`, `0`, `off` y `no`. Todo lo demas (incluido el
     * `1` del banco) enciende. Con `Boolean.getBoolean` solo `"true"` encendia y un `=1` dejaba la
     * bandera apagada SIN DECIR NADA (landmine 72). (x_x)</p>
     *
     * <p><b>VACIA O AUSENTE = MANDA EL MENU.</b> No es un detalle: un `-Dfoo=bar` que cruza a un
     * `.bat` llega como `-Dfoo` SIN VALOR (landmine 54), asi que una property vacia significa "el
     * flag llego roto", no "el jugador lo quiere apagado". Tratarla como apagada seria apagar el LOD
     * en silencio por un fallo del banco. (x_x)</p>
     */
    static boolean efectivo(String propiedad, boolean menu) {
        if (propiedad == null || propiedad.isBlank()) {
            return menu;
        }

        String v = propiedad.trim().toLowerCase(java.util.Locale.ROOT);

        return !("false".equals(v) || "0".equals(v) || "off".equals(v) || "no".equals(v));
    }

    /**
     * [DELTA] (2026-10-31) LA ELECCION DEL MENU ({@code organellium-engine.properties}).
     *
     * <p>Un fallo al leer el archivo NO puede apagar ni encender nada por su cuenta: se cae al
     * default (APAGADO), que es el estado seguro. (o_-)</p>
     */
    private static boolean menu() {
        Boolean m = menu;

        if (m == null) {
            try {
                m = EngineSettings.load().lod;
            } catch (Throwable t) {
                m = Boolean.FALSE;
            }

            menu = m;
        }

        return m;
    }

    /** [DELTA] (2026-10-31) Olvida la eleccion leida (solo tests: el menu pide reinicio). (o_-) */
    static void olvidarMenu() {
        menu = null;
    }
}
