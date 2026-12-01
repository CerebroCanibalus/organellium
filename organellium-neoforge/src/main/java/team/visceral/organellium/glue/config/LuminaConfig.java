// [DELTA]
package team.visceral.organellium.glue.config;

import net.neoforged.fml.loading.FMLPaths;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * [DELTA] LUMINA (2026-10-21): LA CONFIGURACION DE LA ILUMINACION, DE UN SOLO LUGAR.
 *
 * <p><b>EL NOMBRE</b>: nuestro motor de iluminacion se llama <b>LUMINA</b> (el acronimo va donde
 * antes decia "motor de iluminacion": el menu de opciones, el archivo de configuracion y los
 * logs). Es un acronimo con significado, y el significado se lee IGUAL en ingles y en espanol:</p>
 * <ul>
 *   <li><b>EN</b>: <b>L</b>ightfield <b>U</b>nified <b>M</b>ultiscale <b>I</b>rradiance
 *       <b>N</b>etwork <b>A</b>tlas.</li>
 *   <li><b>ES</b>: <b>L</b>uz <b>U</b>nificada <b>M</b>ultiescala de <b>I</b>rradiancia en
 *       <b>N</b>odos, en <b>A</b>tlas.</li>
 * </ul>
 * <p>La palabra "LUMINA" es el plural de "lumen" (la unidad de flujo luminoso: la misma palabra en
 * los dos idiomas) y en espanol suena como "ilumina" =&gt; el nombre se entiende en los dos
 * idiomas sin traduccion. Lo que describe: el campo de irradiancia MULTIESCALA (near tier a 2
 * bloques, far tier en celdas de 8, y el rebote), UNIFICADO (todo -estatico, dinamico, entidades y
 * sol- en un SOLO volumen), en una RED de celdas con visibilidad, y horneado en un ATLAS en anillo
 * (mundo infinito con memoria acotada).</p>
 *
 * <p><b>LAS CUATRO PERILLAS DE USUARIO</b> (las pide el General 2026-10-21):</p>
 * <ol>
 *   <li><b>Motor de iluminacion (LUMINA)</b>: si esta APAGADO, el juego vuelve a la luz de
 *       VANILLA (el campo no se hornea ni se muestrea, nuestro lightmap no sustituye al de
 *       vanilla, y se apagan las sombras de entidades, el sol y la luz dinamica).</li>
 *   <li><b>Nivel de resolucion</b>: los sub-bloques por bloque del atlas de sombras (1, 2 o 4) =
 *       la nitidez de la silueta (1 byte por bloque, por medio bloque o por cuarto de bloque).</li>
 *   <li><b>Sombras dinamicas de entidades</b>: la silueta de los mobs proyectada sobre la luz
 *       (default OFF: es lo nuevo, lo decide el General con sus ojos).</li>
 *   <li><b>Sombras dinamicas de bloques</b>: la sombra que proyecta la geometria (el sol) (default
 *       ON).</li>
 * </ol>
 *
 * <p><b>DE DONDE SALE CADA VALOR</b>: el <b>-D explicito</b> manda (es el contrato del archivo),
 * luego el <b>archivo del jugador</b> ({@code config/organellium-light.properties}, escrito en la
 * PRIMERA JUGADA con estos defaults y comentado en los dos idiomas), luego el default del codigo.
 * Las claves VIEJAS ({@code organellium.light.entityShadow},
 * {@code organellium.light.shadow.lattice}, {@code organellium.render.sunShadow}) SIGUEN VALIENDO
 * (los instrumentos de prueba y quien las use); las nuevas mandan sobre ellas.</p>
 *
 * <p><b>FAIL-SOFT</b>: si el archivo no se puede leer, se usan los defaults del codigo (el juego
 * arranca igual).</p>
 */
public final class LuminaConfig {

    private static final Logger LOGGER = LogManager.getLogger("Organellium");

    /** El nombre del motor (donde antes decia "motor de iluminacion"). */
    public static final String NAME = "LUMINA";

    /** La expansion del acronimo (ingles). */
    public static final String EXPANSION_EN = "Lightfield Unified Multiscale Irradiance Network Atlas";

    /** La expansion del acronimo (espanol). */
    public static final String EXPANSION_ES = "Luz Unificada Multiescala de Irradiancia en Nodos, en Atlas";

    /** El archivo del jugador (se escribe UNA sola vez, en la primera jugada). */
    public static final String FILE_NAME = "organellium-light.properties";

    // --- las claves nuevas (las del usuario) ---
    public static final String KEY_ENABLED = "organellium.lumina.enabled";
    public static final String KEY_RESOLUTION = "organellium.lumina.resolution";
    public static final String KEY_ENTITY_SHADOWS = "organellium.lumina.entityShadows";
    public static final String KEY_BLOCK_SHADOWS = "organellium.lumina.blockShadows";
    /** [DELTA] F15 (2026-11-17): la luz INDIRECTA (el rebote fino con color). */
    public static final String KEY_BOUNCE = "organellium.lumina.bounce";
    /**
     * [DELTA] P1 LUMINA-P (2026-11-17, noche 12): construir la PIRAMIDE de luz (los niveles gruesos
     * del atlas). Default <b>false</b> a proposito: en P1 la piramide se construye pero NO se usa, y
     * lo unico que hace es costar. El flag existe para MEDIR ese coste con y sin ella en la misma
     * sesion (`docs/plans/luz-piramide.md`, fase P1). Cuando P2 la use, el default cambia.
     */
    public static final String KEY_PIRAMIDE = "organellium.lumina.piramide";
    /**
     * [DELTA] S4-decies-nonies (2026-11-22): el BLOOM de las luces (el halo de los emisores).
     * Va en el ARCHIVO DEL JUGADOR porque es una perilla de gusto (se ve), no un flag de banco.
     * El flag de desarrollo es `organellium.bloom` (archivo del motor / -D) y MANDA sobre este.
     */
    public static final String KEY_BLOOM3D = "organellium.lumina.bloom3d";
    // [DELTA] D0 (2026-11-24): LAS PERILLAS DE OSCURIDAD. Las claves viven AQUI (este es el fichero
    // que las documenta y el que decide el orden de prioridad) y `Oscuridad` las consume: una sola
    // verdad sobre el nombre de cada clave. (o_-)
    public static final String KEY_OSCURIDAD = "organellium.lumina.oscuridad";
    public static final String KEY_OSCURIDAD_NOCHE = "organellium.lumina.oscuridad.noche";
    public static final String KEY_OSCURIDAD_CUEVAS = "organellium.lumina.oscuridad.cuevas";
    public static final String KEY_GAMMA = "organellium.lumina.gamma";

    /**
     * [DELTA] 2026-10-21: la resolucion por defecto. El General la subio a <b>2</b> (media) tras
     * ver en juego que con 1 la GPU va sobrada ("apenas usa la GPU, es muy ligero") y la silueta
     * se veia gorda. 2 = medio bloque por muestra del atlas de sombras.
     *
     * <p>[DELTA] (2026-11-14) <b>4 (ALTA), ERA 2.</b> Pedido del General: "aumenta la resolucion de
     * todas las calidades de LUMINA para ver si nuestras optimizaciones aguantan mayor calidad por
     * defecto". MEDIDO el 2026-10-21 con `scripts/fps_measure.ps1` (30 mobs, la misma escena):
     * lattice 4 = <b>7,185 ms de GPU</b> contra 6,802 con la sombra APAGADA y 7,936 con lattice 2
     * =&gt; dentro de la dispersion del instrumento (~1,1 ms) y MENOS que el 2 en esa corrida. El
     * precio real es VRAM: el atlas de sombras pasa de 9 MB a <b>64-67 MB</b>. (o_O)</p>
     */
    public static final int DEFAULT_RESOLUTION = 4;

    // --- las claves viejas (compatibilidad: siguen mandando si el -D es explicito) ---
    static final String LEGACY_RESOLUTION = "organellium.light.shadow.lattice";
    static final String LEGACY_ENTITY_SHADOWS = "organellium.light.entityShadow";
    // OJO: las sombras de BLOQUES no tienen clave vieja. La idea de "la sombra del sol" (el F-SUN, el
    // CSM del vendor) quedo A MEDIAS y el General decidio (2026-10-21) que NO se anade ni se activa
    // => no se expone aqui (queda fuera de LUMINA, con su flag de desarrollo, OFF por defecto).

    /**
     * [DELTA] LUMINA (2026-10-21): los valores NO son `static final` (se resuelven en
     * {@link #resolve()}), por un motivo MEDIDO: los `static final` se inicializan al CARGAR la
     * clase, y la carga ocurre ANTES de que {@link #run()} escriba el archivo =&gt; se leia el
     * archivo del motor (con la clave VIEJA) en vez del de iluminacion (el que manda) =&gt; las
     * sombras de entidades salian ON con el default OFF (medido el 2026-10-21: el log decia
     * `sombras_entidades=true` con el archivo recien escrito diciendo `false`).
     */
    private static boolean enabled;
    private static int resolution;
    private static boolean entityShadows;
    private static boolean blockShadows;
    /** [DELTA] F15 (2026-11-17): la luz indirecta (rebote fino). */
    private static boolean bounce;
    /** [DELTA] P1 LUMINA-P (2026-11-17, noche 12): construir la piramide (no se usa todavia). */
    private static boolean piramide;
    /** [DELTA] S4-decies-nonies (2026-11-22): el bloom de las luces (default ON). */
    private static boolean bloom3d;

    /** El motor entero (ON = nuestra iluminacion; OFF = la de vanilla). */
    public static boolean engineEnabled() {
        resolve();
        return enabled;
    }

    /** Los sub-bloques por bloque del atlas de sombras (1, 2 o 4). */
    public static int lightResolution() {
        resolve();
        return resolution;
    }

    /** La silueta de los mobs proyectada sobre la luz (default OFF). */
    public static boolean entityShadowsEnabled() {
        resolve();
        return entityShadows;
    }

    /**
     * EL BLOOM de las luces (default ON): el halo de los emisores del campo, OCLUIDO por la
     * profundidad del mundo (un emisor tapado no deja halo encima de lo que tiene delante). Lo puede
     * apagar el jugador en Opciones -&gt; LUMINA ("Bloom 3D"). Es `getNewValue`-able: se aplica al
     * reiniciar.
     */
    public static boolean bloom3dEnabled() {
        resolve();
        return bloom3d;
    }

    /**
     * Las sombras de BLOQUES (default ON): los bloques solidos tapan la luz (un muro hace sombra).
     * OFF = luz plana (la luz atraviesa los muros).
     *
     * <p>OJO: NO es la sombra del sol (el F-SUN, el CSM del vendor): esa quedo A MEDIAS y el General
     * decidio (2026-10-21) que no se anade ni se activa. La de aqui es la OCLUSION del campo de
     * irradiancia, que es la que hace que un muro tape la luz.</p>
     */
    public static boolean blockShadowsEnabled() {
        resolve();
        return blockShadows;
    }

    /** [DELTA] F15 (2026-11-17): la luz INDIRECTA (el rebote fino con color). Default ON. */
    public static boolean bounceEnabled() {
        resolve();
        return bounce;
    }

    /**
     * [DELTA] LUMINA 2.0 P6-quater (2026-11-18): EL REBOTE, EN CALIENTE (y solo en memoria).
     *
     * <p><b>POR QUE EN MEMORIA Y NO EN EL ARCHIVO</b>: es un interruptor de MEDICION. Escribir el
     * archivo del jugador desde el juego es la landmine 129 otra vez (el archivo manda sobre el codigo
     * y no avisa: una clave que quede puesta envenena la corrida siguiente, y ya costo una noche).
     * Quien quiera el cambio permanente edita `organellium-light.properties` con el juego cerrado.</p>
     *
     * <p>Se marca `resolved` para que {@link #resolve()} no vuelva a leer el archivo y pise el valor
     * (el `resolve` esta latcheado, pero esto lo deja explicito).</p>
     */
    public static synchronized void setBounce(boolean on) {
        bounce = on;
        resolved = true;
    }

    /** [DELTA] P1 LUMINA-P (2026-11-17, noche 12): construir la piramide. Default OFF (no se usa). */
    public static boolean piramideEnabled() {
        resolve();
        return piramide;
    }

    /**
     * [DELTA] LUMINA (2026-10-21): las claves que POSEE LUMINA (las nuevas y las viejas).
     *
     * <p>POR QUE ESTA LISTA</p>: {@link EngineAutoConfig#applyIfAbsent(Path)} convierte CADA clave
     * del archivo del motor en un system property. Si una clave de LUMINA pasara por ahi, el
     * <b>-D</b> aparente (que en realidad es una clave del ARCHIVO DEL MOTOR) ganaria al archivo de
     * iluminacion =&gt; el motor leeria el archivo equivocado (medido el 2026-10-21: el log de
     * arranque decia `sombras_entidades=true` con el default OFF, porque el archivo del motor tenia
     * la clave VIEJA `organellium.light.entityShadow=true` de una corrida anterior del
     * instrumento). LUMINA lee sus claves por su cuenta (con su propio orden), asi que el motor no
     * debe inyectarlas.</p>
     */
    private static final java.util.Set<String> OWNED_KEYS = java.util.Set.of(
            KEY_ENABLED, KEY_RESOLUTION, KEY_ENTITY_SHADOWS, KEY_BLOCK_SHADOWS, KEY_BOUNCE,
            KEY_PIRAMIDE, KEY_BLOOM3D, LEGACY_RESOLUTION, LEGACY_ENTITY_SHADOWS);

    /** Si LUMINA es la que lee (y posee) esta clave. */
    public static boolean ownsKey(String key) {
        return OWNED_KEYS.contains(key);
    }

    private LuminaConfig() {
    }

    // ============================================================================================
    // LECTURA
    // ============================================================================================

    /**
     * Resuelve las cuatro perillas (una vez, la primera vez que se piden).
     *
     * <p><b>EL ORDEN (importante)</b>:</p>
     * <ol>
     *   <li>los <b>-D explicitos</b> (la clave nueva y la vieja): mandan sobre cualquier archivo
     *       (el contrato del proyecto: los flags de desarrollo/banco tienen prioridad sobre el
     *       archivo del jugador);</li>
     *   <li>el <b>archivo de iluminacion</b> del jugador (la clave nueva y, si no esta, la vieja);
     *       </li>
     *   <li>el <b>archivo del motor</b> (compatibilidad con lo que ya habia).</li>
     * </ol>
     */
    static synchronized void resolve() {
        if (resolved) {
            return;
        }
        resolved = true;
        // El archivo de iluminacion se ASEGURA antes de leer: si no existia, se escribe con los
        // defaults => es el que manda (y no una clave vieja que quedo en el archivo del motor).
        ensureFile();
        enabled = bool(new String[] { KEY_ENABLED }, true);
        resolution = resolution();
        entityShadows = bool(new String[] { KEY_ENTITY_SHADOWS, LEGACY_ENTITY_SHADOWS }, false);
        blockShadows = bool(new String[] { KEY_BLOCK_SHADOWS }, true);
        // [DELTA] F15 (2026-11-17): el rebote fino ON por defecto -es la luz indirecta que falta y el
        // General la pidio-; el archivo del jugador la apaga con `organellium.lumina.bounce=false`.
        // [DELTA] (2026-11-18) **OFF POR DEFECTO, Y MEDIDO.** El General, al probarlo en el juego:
        // "los bloques colocados se ven horripilantes, incluso peor que LUMINA de antes". A/B con la
        // MISMA escena (6 antorchas, suelo natural, mundo limpio): con la fina ON la luma media es
        // 0,3212 y con la fina OFF 0,1212 sobre 0,1606 de vanilla => **la fina aporta +125 %**. La
        // gruesa (BOUNCE_SCALE, de octubre) estaba ON en los DOS brazos, asi que la regresion es
        // exclusivamente esta feature de ayer. Queda como experimento hasta que P3 la unifique en la
        // piramide con conservacion de energia (docs/plans/luz-piramide.md).
        bounce = bool(new String[] { KEY_BOUNCE }, false);
        // [DELTA] P1 LUMINA-P (2026-11-17, noche 12): OFF por defecto. En P1 la piramide se
        // construye para MEDIR su coste; nadie la lee todavia. Con esto apagado, el frame es
        // exactamente el de antes de P1 (la fase no puede cambiar lo que se ve).
        piramide = bool(new String[] { KEY_PIRAMIDE }, false);
        // [DELTA] S5-V3 (2026-11-23): el bloom nace ON otra vez, ahora CON oclusion por profundidad
        // (el splat muestrea el depth y descarta el halo tapado). El 23-11 se apago porque los halos
        // de fuentes subterraneas se pintaban sobre el terreno; eso es lo que el splat ya no hace. (⌒‿⌒)
        bloom3d = bool(new String[] { KEY_BLOOM3D }, true);
    }

    private static boolean resolved;

    /**
     * [DELTA] LUMINA (2026-10-21): SOLO PARA LOS TESTS. Vuelve a leer las perillas (la
     * resolucion esta memoizada a proposito: los flags se leen UNA vez, al arrancar, como los
     * `static final` del resto del proyecto).
     */
    static void resetForTests() {
        resolved = false;
        enabled = true;
        resolution = DEFAULT_RESOLUTION;
        entityShadows = false;
        blockShadows = true;
        bounce = true;
    }

    /**
     * El valor de una perilla.
     *
     * @param keys  las claves, en orden de prioridad (la nueva primero)
     * @param def   el default del codigo
     */
    static boolean bool(String[] keys, boolean def) {
        String v = value(keys);
        if (v == null) {
            return def;
        }
        String t = v.trim();
        if (t.isEmpty()) {
            return def;
        }
        return "true".equalsIgnoreCase(t) || "1".equals(t) || "yes".equalsIgnoreCase(t);
    }

    /**
     * El valor de la resolucion: la clave nueva, la vieja, o {@link #DEFAULT_RESOLUTION}. Solo
     * potencias de dos (1, 2, 4): la rejilla del atlas tiene que salir EXACTA (si no, el borde del
     * tile sangra).
     *
     * <p>[DELTA] 2026-10-21: el default paso de 1 a <b>2</b> por decision del General (mediada en
     * juego: con 1 la GPU va sobrada y la silueta se ve gorda).</p>
     */
    static int resolution() {
        String v = value(new String[] { KEY_RESOLUTION, LEGACY_RESOLUTION });
        int n = DEFAULT_RESOLUTION;
        if (v != null) {
            try {
                n = Integer.parseInt(v.trim());
            } catch (NumberFormatException e) {
                n = DEFAULT_RESOLUTION;
            }
        }
        if (n != 1 && n != 2 && n != 4) {
            n = DEFAULT_RESOLUTION;
        }
        return n;
    }

    /**
     * El valor crudo: primero los <b>-D explicitos</b> de todas las claves (en orden), luego el
     * <b>archivo de iluminacion</b> (la clave nueva y la vieja) y por ultimo el <b>archivo del
     * motor</b> (la nueva y la vieja).
     *
     * <p>[DELTA] D0 (2026-11-24): paso de {@code private} a {@code public} porque las perillas de
     * OSCURIDAD ({@link team.visceral.organellium.render.lighting.Oscuridad}) se resuelven con el
     * MISMO orden de prioridad. Duplicar el lector seria una segunda verdad sobre que archivo manda
     * (la clase de bug que este plan elimina). (o_-)</p>
     */
    public static String value(String[] keys) {
        for (String key : keys) {
            String v = System.getProperty(key);
            if (v != null) {
                return v;
            }
        }
        // Los archivos: FAIL-SOFT. Si el directorio de configuracion todavia no esta disponible
        // (la clase se cargo antes que el juego), el default manda en vez de reventar el arranque
        // con un ExceptionInInitializerError (el mismo patron que `OrganelliumFlags`).
        try {
            for (String key : keys) {
                String v = readUserValue(lightPath(), key);
                if (v != null) {
                    return v;
                }
            }
            for (String key : keys) {
                String v = EngineAutoConfig.readUserValue(key);
                if (v != null) {
                    return v;
                }
            }
        } catch (Throwable t) {
            return null;                    // todavia no hay FMLPaths => el default manda
        }
        return null;
    }

    /** La ruta del archivo de iluminacion del jugador. */
    static Path lightPath() {
        return FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
    }

    /**
     * Lee una clave del archivo de iluminacion del jugador. Null si el archivo o la clave no
     * existen.
     */
    public static String readUserValue(String key) {
        return readUserValue(lightPath(), key);
    }

    /**
     * Lee una clave del archivo del jugador. Null si el archivo o la clave no existen.
     * (Mismo criterio que {@link EngineAutoConfig#readUserValue(String)}.)
     */
    static String readUserValue(Path path, String key) {
        try {
            if (Files.notExists(path)) {
                return null;
            }
            String prefix = key + "=";
            for (String line : Files.readAllLines(path)) {
                String trimmed = line.trim();
                if (trimmed.startsWith(prefix)) {
                    return trimmed.substring(prefix.length()).trim();
                }
            }
            return null;
        } catch (IOException e) {
            LOGGER.warn("[LUMINA] no pude leer {} ({}): {}", path.getFileName(), key, e.toString());
            return null;
        }
    }

    // ============================================================================================
    // ESCRITURA
    // ============================================================================================

    /**
     * Escribe (o actualiza) UNA clave del archivo del jugador, preservando el resto (header,
     * comentarios y las demas claves). Es el camino del MENU DE OPCIONES.
     */
    public static void writeUserValue(String key, String value) throws IOException {
        writeUserValue(lightPath(), key, value);
    }

    static void writeUserValue(Path path, String key, String value) throws IOException {        if (Files.notExists(path)) {
            writeFirstRun(path);
        }
        String entry = key + "=" + value;
        List<String> lines = new ArrayList<>(Files.readAllLines(path));
        boolean replaced = false;
        String prefix = key + "=";
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).trim().startsWith(prefix)) {
                lines.set(i, entry);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            lines.add(entry);
        }
        Files.writeString(path, String.join("\n", lines) + "\n");
    }

    /**
     * La escritura UNICA (la primera jugada): el archivo con las cuatro perillas y su explicacion
     * en los dos idiomas. Nunca se re-escribe (el jugador manda).
     */
    public static void writeFirstRun(Path path) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("# Organellium - configuracion de ILUMINACION (").append(NAME).append(")\n");
        sb.append("# ").append(EXPANSION_EN).append("\n");
        sb.append("# ").append(EXPANSION_ES).append("\n");
        sb.append("#\n");
        sb.append("# Este archivo se escribe UNA SOLA vez (la primera jugada); Organellium jamas lo\n");
        sb.append("# vuelve a escribir. Edite libremente: lo que ponga aqui manda (los flags -D\n");
        sb.append("# explicitos tienen prioridad sobre este archivo).\n");
        sb.append("#\n");
        sb.append("# ").append(KEY_ENABLED).append(" = ON  ->  la iluminacion de ").append(NAME).append(".\n");
        sb.append("#     OFF ->  el juego usa la luz de VANILLA (y se apagan las sombras de\n");
        sb.append("#     entidades, la del sol y la luz dinamica).\n");
        sb.append(KEY_ENABLED).append("=true\n");
        sb.append("\n");
        sb.append("# ").append(KEY_RESOLUTION).append(" = 1 | 2 | 4  ->  sub-bloques por bloque del\n");
        sb.append("#     atlas de sombras: 1 = 1 byte por bloque, 2 = por medio bloque, 4 = por\n");
        sb.append("#     cuarto de bloque. Mas nitido = mas VRAM (1 MB / 9 MB / 64 MB) y mas coste\n");
        sb.append("#     de proyeccion. Afecta a las sombras de entidades. Default: 4 (alta).\n");
        sb.append(KEY_RESOLUTION).append("=").append(DEFAULT_RESOLUTION).append("\n");
        sb.append("\n");
        sb.append("# ").append(KEY_ENTITY_SHADOWS).append(" = ON ->  los mobs proyectan su silueta\n");
        sb.append("#     sobre la luz que los ilumina (default OFF: es lo nuevo).\n");
        sb.append(KEY_ENTITY_SHADOWS).append("=false\n");
        sb.append("\n");
        sb.append("# ").append(KEY_BLOCK_SHADOWS).append(" = ON ->  los bloques solidos tapan la\n");
        sb.append("#     luz (un muro hace sombra). OFF -> luz plana: la luz atraviesa los\n");
        sb.append("#     muros (default ON).\n");
        sb.append(KEY_BLOCK_SHADOWS).append("=true\n");
        sb.append("\n");
        sb.append("# ").append(KEY_BOUNCE).append(" = ON ->  la luz INDIRECTA (el rebote con\n");
        sb.append("#     color de las superficies). EXPERIMENTO, default OFF: medido el 18-11 en el\n");
        sb.append("#     arnes, con el ON la luma media de la escena es 0,3212 contra 0,1212 con el OFF\n");
        sb.append("#     sobre 0,1606 de vanilla => aporta +125 % de luz. Se queda como experimento hasta\n");
        sb.append("#     que P3 lo unifique en la piramide con conservacion de energia.\n");
        // [DELTA] (2026-11-18): AQUI SE ESCRIBIA `true`. El default del codigo es `false` desde el
        // 18-11 (medido, ver arriba) y el archivo PISA al codigo => toda instalacion nueva arrancaba
        // con el rebote encendido y el mundo un 125 % mas claro, sin que nadie lo pidiera.
        // Un default se escribe UNA vez: si no coincide con el del codigo, el del codigo no existe.
        sb.append(KEY_BOUNCE).append("=false\n");
        // [DELTA] D0 (2026-11-24): LOS NIVELES DE OSCURIDAD. Default `vanilla` = IDENTIDAD (el shader
        // ni entra), asi que una instalacion nueva ve exactamente lo de antes de D0. La tabla de
        // presets y las tres perillas se explican aqui porque este archivo se escribe UNA vez (L110:
        // subir un default no llega a una instalacion existente, pero la DOCUMENTACION si).
        sb.append("\n");
        sb.append("# ").append(KEY_OSCURIDAD).append(" = vanilla | suave | dura | extrema | personalizado\n");
        sb.append("#     Niveles de oscuridad (noche y cuevas). `vanilla` = identidad (lo de antes).\n");
        sb.append("#     El DIA no se toca con NINGUN preset: la oscuridad solo aparece cuando se\n");
        sb.append("#     apaga el cielo. `personalizado` usa las tres claves de abajo.\n");
        sb.append("#     Tabla: suave = 1.25 / 0.50 / 0.95 - dura = 0.60 / 0.15 / 1.15\n");
        sb.append("#            extrema = 0.20 / 0.00 / 1.30.\n");
        sb.append(KEY_OSCURIDAD).append("=vanilla\n");
        sb.append("\n");
        sb.append("# ").append(KEY_OSCURIDAD_NOCHE).append(" = 0.0 .. 1.5  ->  escala la luz de CIELO de la\n");
        sb.append("#     noche. 0 = noche negra, 1 = vanilla, >1 mas suave. Con el sol arriba no hace nada.\n");
        sb.append("# ").append(KEY_OSCURIDAD_CUEVAS).append(" = 0.0 .. 1.0  ->  el FONDO del ambiente donde\n");
        sb.append("#     ninguna fuente ilumina. 0 = negro puro, 1 = vanilla. La luz de una fuente\n");
        sb.append("#     (una antorcha, la lava) NO se reescala.\n");
        sb.append("# ").append(KEY_GAMMA).append(" = 0.7 .. 1.6  ->  curva del extremo OSCURO.\n");
        sb.append("#     1 = identidad; >1 hunde la penumbra; el dia y el centro de un charco no cambian.\n");
        sb.append("#\n");
        sb.append("# CADA DIMENSION puede tener su propia ambientacion: agregue el id de la dimension\n");
        sb.append("# al final de la clave. Sin entrada, HEREDA el valor global.\n");
        sb.append("#   ").append(KEY_OSCURIDAD_NOCHE).append(".minecraft:the_nether=0.0\n");
        sb.append("#   ").append(KEY_OSCURIDAD_CUEVAS).append(".minecraft:the_nether=0.0\n");
        sb.append("#   ").append(KEY_GAMMA).append(".minecraft:the_end=1.0\n");
        Path dir = path.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        Files.writeString(path, sb.toString());
    }

    /**
     * Se ASEGURA de que el archivo de iluminacion exista (la primera jugada lo escribe con los
     * defaults). Idempotente: si ya existe, no se toca (el jugador manda).
     */
    private static void ensureFile() {
        try {
            Path path = lightPath();
            if (Files.notExists(path)) {
                writeFirstRun(path);
                LOGGER.info("[LUMINA] primera jugada: configuracion de iluminacion escrita en {}",
                        path.getFileName());
            }
        } catch (Throwable t) {
            LOGGER.warn("[LUMINA] no pude preparar el archivo de iluminacion (se usan los defaults)");
        }
    }

    /**
     * La entrada del arranque: asegura el archivo, resuelve las perillas y avisa de la configuracion
     * efectiva (para que el log diga la verdad y no un default).
     */
    public static void run() {
        try {
            ensureFile();
            resolve();
            // [DELTA] (2026-11-18): `rebote` TAMBIEN en la linea. Faltaba, y por eso una corrida entera
            // de la madrugada se midio con el rebote fino ENCENDIDO creyendo que estaba apagado (el
            // default del codigo es false, pero el archivo del jugador mandaba `true`: L110). Un flag
            // que cambia lo que se ve y no sale en el log es un flag que miente.
            LOGGER.info("[LUMINA] motor={} resolucion={} sombras_entidades={} sombras_bloques={} rebote={}",
                    enabled ? "ON" : "OFF (vanilla)", resolution, entityShadows, blockShadows, bounce);
            // OJO: la linea "sombra: lattice=N" la escribe `OrganelliumField` (que corre DESPUES, con
            // el atlas ya creado) => el instrumento de medicion lee esa, no esta. Si se duplicase aqui,
            // las dos dirian lo mismo, pero es ruido.
        } catch (Throwable t) {
            LOGGER.error("[LUMINA] fallo al escribir la configuracion (se usan los defaults)", t);
        }
    }}
