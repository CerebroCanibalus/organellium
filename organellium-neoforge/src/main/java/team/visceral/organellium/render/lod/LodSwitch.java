// [DELTA] (2026-10-31) - Module: neoforge
//
// EL INTERRUPTOR DEL LOD, EN UN SOLO SITIO.
//
// POR QUE EXISTE: el LOD estaba repartido en CINCO `static final boolean` leidos de system
// properties en cinco ficheros distintos (`lod.enabled`, `lod.draw`, `lod.almacen`, `lod.carga`,
// `lod.chunks`). Sin un dueno, "encender el LOD" eran cinco `-D` y no habia forma de gobernarlo
// desde un solo sitio.
//
// [DELTA] (2026-11-15) EL LOD YA NO ES UNA OPCION DE JUGADOR. Quedo descartado para el primer
// playtest publico: se saco del menu y su clave desaparecio de `organellium-engine.properties`.
// Hoy la UNICA via es la property de desarrollo (`-Dorganellium.lod.*`), que es lo que usan el
// banco y los gametests. El subsistema sigue en el codigo, apagado y sin interruptor.
//
// LA PRECEDENCIA: PROPERTY > (menu, que ya no existe). Si la property esta puesta manda ella; si no,
// esto devuelve APAGADO. (o_-)
//
// Y EL MAESTRO NO ENCIENDE EL CAMINO VIEJO: `lod.enabled` (el productor de ALTURAS) y `lod.carga`
// (el cargador de chunks, que es el que producia los tirones medidos) siguen siendo de DESARROLLO y
// apagados por defecto. Encender el LOD en el menu enciende lo que dibuja (el anillo desde el
// almacen de voxels), no lo que se midio como malo. (x_x)
//
// [DELTA] (2026-11-01) EL LOD SIGUE **APAGADO POR DEFECTO** (el General lo aclaro: lo que se
// enciende por defecto es `organellium.fog.depthDirect`, NO el LOD). El default vive en
// `EngineSettings`; aqui solo el guard de MULTIJUGADOR (landmine 57: el almacen de voxels NO tiene
// sync de red verificado => el LOD del cliente no coincide con los chunks del servidor => en
// multijugador el LOD se apaga, salvo que se fuerce por property, que es la via de DESARROLLO y de
// los A/B).
//
// OJO CON EL PATRON DE LECTURA: `Boolean.getBoolean("x")` SOLO acepta `"true"` (landmine 72), asi
// que un `-Dx=1` apagaria la bandera EN SILENCIO. Aqui se usa el patron del repo
// (`!"false".equalsIgnoreCase(...)`), que ademas deja `=1`/`=on` encendidos. (o_-)
package team.visceral.organellium.render.lod;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import team.visceral.organellium.glue.config.EngineSettings;

/**
 * El interruptor del LOD: la opcion del menu y las system properties de desarrollo. Ver la cabecera.
 */
public final class LodSwitch {

    /** [DELTA] (2026-11-01) El log del guard de multijugador (una vez). */
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/LOD");

    /** [DELTA] (2026-11-01) Ya se aviso del apagado por multijugador (una vez). */
    private static volatile boolean avisoMultijugador;

    /** [DELTA] (2026-10-31) EL MAESTRO: el interruptor global del LOD (hoy solo por property). (o_-) */
    public static final String FLAG_MAESTRO = "organellium.lod.enabled";

    /** [DELTA] (2026-10-31) Dibujar el anillo (por defecto: lo que diga el maestro). (o_-) */
    public static final String FLAG_DIBUJO = "organellium.lod.draw";

    /** [DELTA] (2026-10-31) Leer el anillo del ALMACEN de voxels (por defecto: el maestro). (o_-) */
    public static final String FLAG_ALMACEN = "organellium.lod.almacen";

    /** [DELTA] (2026-10-31) El cargador de chunks del LOD viejo: DESARROLLO, apagado. (o_-) */
    public static final String FLAG_CARGA = "organellium.lod.carga";

    /** [DELTA] (2026-10-31) El camino de ALTURAS: DESARROLLO, apagado. (o_-) */
    public static final String FLAG_CHUNKS = "organellium.lod.chunks";

    private LodSwitch() {
    }

    /** [DELTA] (2026-10-31) EL MAESTRO: hay LOD? (property &gt; apagado; ya no hay menu). (o_-) */
    public static boolean activo() {
        return efectivo(System.getProperty(FLAG_MAESTRO), menuSeguro());
    }

    /**
     * [DELTA] (2026-11-01) EL GUARD DE MULTIJUGADOR (landmine 57).
     *
     * <p>El almacen de voxels **no tiene sync de red** =&gt; el LOD del cliente no coincide con los
     * chunks del servidor =&gt; en multijugador el LOD del menu se APAGA (y avisa una vez, para que
     * el "no se ve" no se confunda con "no funciona"). La property sigue mandando: el que fuerza
     * el LOD en multijugador sabe lo que hace (es la via de DESARROLLO y de los A/B).</p>
     */
    private static boolean menuSeguro() {
        boolean m = menu();
        if (!m) {
            return false;
        }
        if (enMultijugador()) {
            if (!avisoMultijugador) {
                avisoMultijugador = true;
                LOGGER.warn("[lod] APAGADO en multijugador: el almacen de voxels no tiene sync de red "
                        + "(landmine 57) => el LOD del cliente no coincidiria con los chunks del "
                        + "servidor. Para forzarlo: -D{}=true", FLAG_MAESTRO);
            }
            return false;
        }
        return true;
    }

    /**
     * [DELTA] (2026-11-01) ¿ESTAMOS CONECTADOS A UN SERVIDOR **REMOTO**? (el cliente vivo no lo
     * esta nunca).
     *
     * <p><b>LA TRAMPA (MEDIDA 01-11):</b> `Minecraft.getConnection()` NO es null en single-player
     * (es el `LocalClientPacketListener` del servidor integrado) =&gt; mirar solo eso apagaba el
     * LOD en TODOS los clientes, tambien en single-player (lo cazó el banco: el WARN salia con el
     * mundo local). Lo que dice "multijugador" es que **no** haya servidor integrado: en ese caso
     * el `connection` es el de un servidor remoto.</p>
     */
    private static boolean enMultijugador() {
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            if (mc == null || mc.getConnection() == null) {
                return false;
            }
            // [DELTA] (2026-11-01) Sin servidor integrado => servidor remoto => multijugador.
            return mc.getSingleplayerServer() == null;
        } catch (Throwable t) {
            return false;
        }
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
     * [DELTA] (2026-10-31) LA ELECCION DEL MENU: YA NO EXISTE (2026-11-15).
     *
     * <p>El LOD salio del menu y de {@code organellium-engine.properties} en la auditoria del primer
     * playtest. Se conserva el punto de lectura para dejar la regla en un solo sitio y para que el
     * dia que vuelva (si vuelve) el cambio sea de una linea: hoy devuelve APAGADO, que es el estado
     * seguro. (o_-)</p>
     */
    private static boolean menu() {
        return false;
    }
}
