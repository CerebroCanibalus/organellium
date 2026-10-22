// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * [DELTA] C6: EL MOTOR DEL MUNDO (el coral se declara POR MUNDO, una sola vez).
 *
 * <p>LA REGLA (del General): <b>un mundo viejo NO se toca</b>. El motor se decide la primera vez
 * que el mundo se abre con esta build y se escribe en {@code <save>/organellium-coral.json}:
 * <ul>
 *   <li>si el archivo <b>no existe</b> =&gt; se decide ahora: {@code coral} si hay GPU, si no
 *       {@code cpu}, y se escribe;</li>
 *   <li>si <b>existe</b> =&gt; manda el archivo, AUNQUE la GPU haya aparecido o desaparecido
 *       (un mundo no puede cambiar de terreno a mitad: el terreno de un mundo coral es "del
 *       coral" y el de uno viejo es el de vanilla);</li>
 *   <li>el archivo guarda tambien la <b>version</b> del formato, el <b>seed</b> y si el coral va
 *       en <b>fp32</b>: sin eso, dos builds distintas del mismo mundo serian mundos distintos por
 *       la espalda del que juega.</li>
 * </ul>
 *
 * <p>QUE <b>NO</b> HACE: no decide si la GPU esta disponible (eso lo dice el dispositivo) ni
 * enruta nada todavia (el enrutado es del Corazon: esta clase es la VERDAD del mundo, y el
 * Corazon la obedece).
 */
public final class OrganelliumCoralMotor {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** El nombre del archivo dentro de la carpeta del mundo. */
    public static final String ARCHIVO = "organellium-coral.json";

    /** La version del formato (si cambia, un mundo viejo se sigue leyendo como pueda). */
    public static final int VERSION = 1;

    public static final String CORAL = "coral";
    public static final String CPU = "cpu";

    private OrganelliumCoralMotor() {
    }

    /** [DELTA] La verdad del mundo: que motor, con que seed y con que precision. */
    public record Descriptor(String motor, long seed, boolean fp32, int celda, int version) {

        public boolean esCoral() {
            return CORAL.equals(this.motor);
        }

        public JsonObject aJson() {
            JsonObject o = new JsonObject();
            o.addProperty("version", this.version);
            o.addProperty("motor", this.motor);
            o.addProperty("seed", this.seed);
            o.addProperty("fp32", this.fp32);
            o.addProperty("celda", this.celda);
            return o;
        }

        public static Descriptor deJson(JsonObject o) {
            return new Descriptor(
                    o.has("motor") ? o.get("motor").getAsString() : CPU,
                    o.has("seed") ? o.get("seed").getAsLong() : 0L,
                    !o.has("fp32") || o.get("fp32").getAsBoolean(),
                    o.has("celda") ? o.get("celda").getAsInt()
                            : OrganelliumCoral.Cell.CHUNKS_PER_CELL,
                    o.has("version") ? o.get("version").getAsInt() : 0);
        }
    }

    /**
     * [DELTA] La verdad del mundo: lee el archivo o lo decide y lo escribe.
     *
     * @param mundo       la carpeta del mundo (la del save)
     * @param seed        el seed del mundo (solo se usa al DECIDIR)
     * @param hayGpu      si el dispositivo esta disponible AHORA
     * @param celda       los chunks por lado de la celda del coral
     */
    public static Descriptor decidir(Path mundo, long seed, boolean hayGpu, int celda) {
        Path archivo = mundo.resolve(ARCHIVO);
        if (Files.isRegularFile(archivo)) {
            try {
                String txt = Files.readString(archivo, StandardCharsets.UTF_8);
                Descriptor d = Descriptor.deJson(JsonParser.parseString(txt).getAsJsonObject());
                if (d.version() != VERSION) {
                    LOGGER.warn("[W-GPU coral] el descriptor del mundo es de la version {} (la "
                            + "build usa {}): manda el archivo ({})", d.version(), VERSION,
                            d.motor());
                }
                if (d.seed() != seed) {
                    LOGGER.warn("[W-GPU coral] el descriptor dice seed {} y el mundo {}: manda "
                            + "el archivo (no se cambia el terreno de un mundo)", d.seed(), seed);
                }
                LOGGER.info("[W-GPU coral] el mundo ya declaro su motor: {} (fp32={} celda={})",
                        d.motor(), d.fp32(), d.celda());
                return d;
            } catch (IOException | RuntimeException e) {
                // Un archivo ilegible NO puede degenerar en "cambiar el motor a la callada":
                // se cae a CPU (lo que no arriesga el terreno nuevo) y se avisa.
                LOGGER.error("[W-GPU coral] el descriptor del mundo no se pudo leer ({}): el "
                        + "mundo se genera por CPU (no se cambia su terreno)", e.toString());
                return new Descriptor(CPU, seed, false, celda, VERSION);
            }
        }
        Descriptor nuevo = new Descriptor(hayGpu ? CORAL : CPU, seed, hayGpu, celda, VERSION);
        try {
            Files.createDirectories(mundo);
            Files.writeString(archivo, nuevo.aJson().toString(), StandardCharsets.UTF_8);
            LOGGER.info("[W-GPU coral] el mundo declara su motor: {} (gpu={} seed={})",
                    nuevo.motor(), hayGpu, seed);
        } catch (IOException e) {
            LOGGER.error("[W-GPU coral] no se pudo escribir {}: el mundo va por CPU en esta "
                    + "sesion (y la decision se vuelve a intentar al abrirlo otra vez) ({})",
                    ARCHIVO, e.toString());
            return new Descriptor(CPU, seed, false, celda, VERSION);
        }
        return nuevo;
    }
}
