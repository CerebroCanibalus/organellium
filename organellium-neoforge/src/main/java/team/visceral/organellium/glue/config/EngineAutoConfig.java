// [DELTA]
package team.visceral.organellium.glue.config;

import net.neoforged.fml.loading.FMLPaths;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Auto-configuracion de motor en la PRIMERA JUGADA (decision General
 * 2026-10-07: cerrar worldgen y dejar el default optimo para jugador nuevo).
 *
 * <p>Mecanica (los 3 requisitos del General):</p>
 * <ol>
 *   <li>Primera jugada (archivo ausente) -&gt; detecta hardware -&gt; ESCRIBE
 *       {@code config/organellium-engine.properties} UNA SOLA VEZ.</li>
 *   <li>Cada arranque -&gt; LEE el archivo y aplica cada clave como system
 *       property SOLO si no hay {@code -D} explicito (flags de dev/bench
 *       mandan; el reforward de build.gradle.kts deja dev inmune al archivo).</li>
 *   <li>NUNCA vuelve a escribir: si el jugador edita, su valor manda para
 *       siempre. Borrar el archivo = pedir re-auto-tune (se re-crea).</li>
 * </ol>
 *
 * <p>Se ejecuta desde {@code OrganelliumPreLaunch.onPreLaunch()} (invocado por
 * {@code MixinPlugin.onLoad} = antes de construir mods, antes de
 * {@code FerrumiusConfig.init()} y de cualquier {@code static final} de flags).</p>
 *
 * <p>Set conservador validado (General 2026-10-07): motor si cores &gt;= 4
 * (bench: +54% ch/s, parallelism 2.13 en 6 cores), fastnoise (W3.10),
 * smoothSending (ON list), ferrumius ON. FAIL-SOFT: cualquier error deja el
 * juego arrancando con los defaults de codigo.</p>
 */
public final class EngineAutoConfig {

    private static final Logger LOGGER = LogManager.getLogger("Organellium");

    /** Nombre del archivo (visible y editable por el jugador). */
    static final String FILE_NAME = "organellium-engine.properties";

    /** Motor necesita headroom de paralelismo: bench medido en 6 cores. */
    static final int MOTOR_MIN_CORES = 4;

    private EngineAutoConfig() {
    }

    /** Punto de entrada production (PreLaunch). Fail-soft: jamas rompe el arranque. */
    public static void run() {
        try {
            Path path = configPath();
            if (Files.notExists(path)) {
                writeFirstRun(path);
                LOGGER.info("[AutoConfig] primera jugada: perfil de hardware escrito en {} (cores={}, heapMax={}MB)",
                        path.getFileName(), cores(), Runtime.getRuntime().maxMemory() >> 20);
            }
            else {
                // [DELTA] (2026-11-13) INSTALACION EXISTENTE: anadir las claves del stack
                // validado que falten, sin tocar ni una que el jugador ya tenga. Sin esto, la
                // mejora solo la veria una instalacion nueva, y el 99 % no lo es. (o_-)
                ensureStackKeys(path);
            }
            applyIfAbsent(path);
            warnIfHeapLow();
        } catch (Throwable t) {
            LOGGER.error("[AutoConfig] fallo (se usan los defaults de codigo, flags -D siguen mandando)", t);
        }
    }

    /** Ruta canonica del archivo del jugador (el UNICO archivo de motor). */
    static Path configPath() {
        return FMLPaths.CONFIGDIR.get().resolve(FILE_NAME);
    }

    /**
     * Lee el valor actual de una clave en el archivo del jugador.
     * Null si el archivo o la clave no existen (o error de IO -> warn).
     */
    public static String readUserValue(String key) {
        return readUserValue(configPath(), key);
    }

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
            LOGGER.warn("[AutoConfig] no pude leer {} ({}): {}", path.getFileName(), key, e.toString());
            return null;
        }
    }

    /**
     * Escribe/actualiza UNA clave preservando header, comentarios y las demas
     * claves. Es el camino del JUGADOR (menu de opciones); run() jamas escribe
     * si el archivo existe. Si el archivo falta, crea primero el perfil base.
     */
    public static void writeUserValue(String key, String value) throws IOException {
        writeUserValue(configPath(), key, value);
    }

    static void writeUserValue(Path path, String key, String value) throws IOException {
        if (Files.notExists(path)) {
            writeFirstRun(path);
        }
        String entry = key + "=" + value;
        java.util.List<String> lines = Files.readAllLines(path);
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
     * Perfil conservador validado. Exposed para tests (cores inyectables).
     *
     * <p>[DELTA] LUMINA (2026-10-21): la iluminacion NO va aqui. OJO: `applyIfAbsent` convierte
     * CADA clave de este archivo en un system property =&gt; si la clave de LUMINA estuviera aqui, su
     * "true" PISARIA el valor del archivo del jugador
     * ({@code organellium-light.properties}) =&gt; el jugador no podria apagar el motor. El archivo
     * de iluminacion POSEE sus cuatro claves enteras (y se escribe en la primera jugada con los
     * defaults: motor ON).</p>
     */
    static Properties detectProfile(int cores) {
        return detectProfile(cores, "off");
    }

    /**
     * [DELTA] (2026-11-07) **MARX ES EL MOTOR POR DEFECTO** (decision del General: LENIN sigue
     * siendo demasiado experimental para que lo elija la casa).
     *
     * <p>Antes esto preguntaba por un device OpenCL con fp64 y escribia {@code on} (LENIN) si lo
     * habia. Consecuencia: TODO el que tenia GPU arrancaba en el camino experimental sin haberlo
     * pedido, y los tickets de "se ve raro" llegaban con el motor equivocado puesto. Ahora el
     * primer arranque escribe {@code off} (MARX) SIEMPRE y LENIN se elige en el menu (Worldgen -&gt;
     * Worldgen Engine) o con {@code -Dorganellium.gpu=on}.</p>
     *
     * <p>NO se migran los archivos que ya existen: si un jugador ya tiene {@code on}, ese valor es
     * suyo (pudo elegirlo en el menu) y reescribirlo seria pisarle una decision. El archivo se
     * escribe UNA vez y manda siempre.</p>
     */
    static String detectEngine() {
        LOGGER.info("[AutoConfig] motor por defecto MARX (CPU); LENIN (GPU) es opt-in desde el menu");
        return "off";
    }

    static Properties detectProfile(int cores, String engine) {
        Properties p = new Properties();
        p.setProperty("organellium.gpu", engine);
        p.setProperty("organellium.motor.enabled", Boolean.toString(cores >= MOTOR_MIN_CORES));
        p.setProperty("organellium.fastnoise", "true");
        p.setProperty("organellium.smoothSending", "true");
        p.setProperty("ferrumius.enabled", "true");
        // [DELTA] (2026-11-13) EL STACK VALIDADO. Medido en r8, 289 chunks, maquina limpia:
        // 63,35 ch/s, la mejor tasa del proyecto, con NOISE un 82,5 % mas barato.
        // Ver docs/plans/stacks.md y docs/perf/ab-ledger.md (entrada 13-11 noche bis). (^o^)
        p.putAll(stackProfile(cores));
        return p;
    }

    /**
     * [DELTA] (2026-11-13) Las claves del STACK VALIDADO, en un solo sitio. (^o^)
     *
     * <p><b>MEDIDO</b> (13-11, pregen r8, 289 chunks, maquina limpia, 2 reps):
     * {@code pastor.bomba} + {@code coral.reglas} + {@code coral.barba} dan <b>63,35 ch/s</b>
     * -la mejor tasa del proyecto, el registro anterior era 62,0- y {@code NOISE} cae de
     * 1,021 a 0,179 ms (-82,5 %). Con otro programa usando la GPU, el mismo brazo daba
     * 31-44 ch/s: el ruido costaba ~50 %.</p>
     *
     * <p><b>La bomba va gateada por nucleos</b>: son {@code APC-1} hilos mas de worldgen, y
     * por debajo de {@value #MOTOR_MIN_CORES} no hay donde ponerlos. (mu_mu)</p>
     */
    static Properties stackProfile(int cores) {
        Properties p = new Properties();
        p.setProperty("organellium.coral.enabled", "true");
        p.setProperty("organellium.coral.reglas", "true");
        p.setProperty("organellium.coral.barba", "true");
        p.setProperty("organellium.pastor.bomba", Boolean.toString(cores >= MOTOR_MIN_CORES));
        return p;
    }

    /**
     * [DELTA] (2026-11-13) ANIADE las claves del stack que FALTEN. Nunca sobrescribe un valor
     * existente: el contrato de "el jugador manda" sigue intacto, lo unico que cambia es que
     * el archivo ya no se queda congelado en el perfil de la version con la que nacio. (o_-)
     */
    static void ensureStackKeys(Path path) throws IOException {
        Properties stack = stackProfile(cores());
        java.util.List<String> lines = Files.readAllLines(path);
        boolean changed = false;
        for (String key : stack.stringPropertyNames()) {
            String prefix = key + "=";
            boolean present = false;
            for (String line : lines) {
                if (line.trim().startsWith(prefix)) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                lines.add(key + "=" + stack.getProperty(key));
                changed = true;
                LOGGER.info("[AutoConfig] stack: clave nueva {}={} (no existia en el archivo)",
                        key, stack.getProperty(key));
            }
        }
        if (changed) {
            Files.writeString(path, String.join("\n", lines) + "\n");
        }
    }

    /**
     * Escritura UNICA con header explicativo. Jamas se llama si el archivo ya
     * existe (ese es el contrato entero del archivo).
     */
    static void writeFirstRun(Path path) throws IOException {
        Properties profile = detectProfile(cores(), detectEngine());
        StringBuilder sb = new StringBuilder();
        sb.append("# Organellium - configuracion de motor (auto-generada en la PRIMERA JUGADA).\n");
        sb.append("# Organellium NUNCA cambia un valor que pongas aqui. Solo puede ANIADIR\n");
        sb.append("# claves nuevas del stack cuando una version trae una mejora medida.\n");
        sb.append("# Edite libremente: lo que ponga aqui manda (los flags -D explicitos tienen\n");
        sb.append("# prioridad sobre este archivo). Borrarlo = pedir re-auto-tune en el proximo\n");
        sb.append("# arranque. Claves: cualquier system property organellium.* / ferrumius.*.\n");
        sb.append("# Perfil: conservador validado (motor si cores>=").append(MOTOR_MIN_CORES)
          .append(", fastnoise, smoothSending, ferrumius).\n");
        for (String key : profile.stringPropertyNames()) {
            sb.append(key).append('=').append(profile.getProperty(key)).append('\n');
        }
        Path dir = path.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        Files.writeString(path, sb.toString());
    }

    /** Lee el archivo y aplica cada clave SOLO si no hay -D explicito. */
    static void applyIfAbsent(Path path) throws IOException {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            props.load(in);
        }
        int applied = 0;
        int skipped = 0;
        int lumina = 0;
        for (String key : props.stringPropertyNames()) {
            String value = props.getProperty(key);
            if (key.isBlank() || value == null || value.isBlank()) {
                continue;
            }
            // [DELTA] LUMINA (2026-10-21): las claves de la ILUMINACION NO se inyectan aqui.
            // POR QUE: al inyectarlas, una clave del ARCHIVO DEL MOTOR se vuelve indistinguible de
            // un -D explicito => el motor leeria el archivo equivocado (medido el 2026-10-21: el log
            // decia `sombras_entidades=true` con el default OFF, por la clave VIEJA
            // `organellium.light.entityShadow=true` que dejo una corrida del instrumento). LUMINA
            // lee sus claves por su cuenta, con su propio orden (-D > archivo de luz > archivo del
            // motor).
            if (LuminaConfig.ownsKey(key)) {
                lumina++;
                continue;
            }
            if (System.getProperty(key) != null) {
                skipped++;
                continue;
            }
            System.setProperty(key, value.trim());
            applied++;
        }
        LOGGER.info("[AutoConfig] {} aplicadas, {} omitidas por -D explicito, {} de LUMINA "
                        + "(las lee LUMINA) ({})",
                applied, skipped, lumina, path.getFileName());
    }

    private static int cores() {
        return Runtime.getRuntime().availableProcessors();
    }

    /**
     * Advisory ONLY (no seteamos nada): el heap de una JVM corriendo no se puede
     * cambiar en runtime; recomendacion en log para el jugador con heap chico.
     */
    private static void warnIfHeapLow() {
        long heapMb = Runtime.getRuntime().maxMemory() >> 20;
        if (heapMb < 3072) {
            LOGGER.warn("[AutoConfig] heap maximo {}G (<3G): se recomienda -Xmx4G en los "
                    + "argumentos del launcher para evitar OOM con chunks en vista alta.", heapMb / 1024);
        }
    }
}
