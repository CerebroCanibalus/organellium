// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.gui;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
import com.google.gson.JsonParseException;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.api.options.TextProvider;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.network.chat.Component;
import team.visceral.organellium.glue.config.ConfigMigrator;

import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import static team.visceral.organellium.Organellium.MODID;

public class OrganelliumOptions {
    private static final String DEFAULT_FILE_NAME = MODID + "-options.json";

    /**
     * [DELTA] (2026-10-31) LA VERSION DEL FICHERO: la migracion de los valores por defecto.
     *
     * <p><b>POR QUE HACE FALTA.</b> GSON escribe el valor del fichero ENCIMA del default del codigo
     * (`fromJson`), asi que cambiar un default NO cambia nada en la maquina de nadie: el fichero
     * manda para siempre. Es la landmine 67 con otro disfraz, y con la niebla se veia literalmente
     * (el fichero del General decia `fog_start: 0.55` y `fog_gpu: false` mientras el codigo decia
     * 0,18 y `true`). Sin version, "ajustar la niebla" es un cambio que no llega a la pantalla.</p>
     *
     * <p><b>COMO SE USA.</b> 0 = fichero anterior a esta version (o fichero nuevo: la migracion es
     * idempotente). Se sube SOLO cuando la migracion ha corrido, y el fichero se reescribe con el
     * valor nuevo. Una vez por maquina, no en cada arranque. (x_x)</p>
     */
    public int configVersion = 0;

    /** [DELTA] (2026-10-31) La version que escribe esta build. (o_-) */
    public static final int CONFIG_VERSION = 1;

    public final QualitySettings quality = new QualitySettings();
    public final AdvancedSettings advanced = new AdvancedSettings();
    public final PerformanceSettings performance = new PerformanceSettings();
    public final NotificationSettings notifications = new NotificationSettings();

    private boolean readOnly;

    private Path configPath;

    public static OrganelliumOptions defaults() {
        var options = new OrganelliumOptions();
        options.configPath = getConfigPath(DEFAULT_FILE_NAME);

        return options;
    }

    public static class PerformanceSettings {
        public int chunkBuilderThreads = 0;
        @SerializedName("always_defer_chunk_updates_v2") // this will reset the option in older configs
        public boolean alwaysDeferChunkUpdates = true;

        public boolean animateOnlyVisibleTextures = true;
        public boolean useEntityCulling = true;
        public boolean useFogOcclusion = true;
        public boolean useBlockFaceCulling = true;
        public boolean useCompactVertexFormat = true;
        @SerializedName("use_translucent_face_sorting_v2")
        public boolean useTranslucentFaceSorting = true;
        /**
         * [DELTA] 2026-10-22: el ANALIZADOR de translucidos del backend Vulkan
         * ({@code TranslucentSortVulkan}): clasifica cada seccion en NONE/STATIC/DYNAMIC para que el
         * re-sort por frame se gaste solo donde el orden cambia de verdad. Medido: DYNAMIC cae de
         * 100% a 20,7% de las secciones. Es perilla de JUGADOR (json), y el system property
         * {@code organellium.render.translucency.analyzer} la PISA para desarrollo. (^-^)
         */
        public boolean useTranslucentQuadAnalyzer = true;
        public boolean useRenderPassOptimization = true;
        public boolean useNoErrorGLContext = true;
    }

    public static class AdvancedSettings {
        public boolean enableMemoryTracing = false;
        public boolean useAdvancedStagingBuffers = true;
        public boolean disableIncompatibleModWarnings = false;

        public int cpuRenderAheadLimit = 3;
    }

    public static class QualitySettings {
        public GraphicsQuality weatherQuality = GraphicsQuality.DEFAULT;
        public GraphicsQuality leavesQuality = GraphicsQuality.DEFAULT;
        // [DELTA] (2026-10-29) Fase B: culling interno de hojas incluso en modo FANCY (opt-in).
        // En modo FAST el culling es siempre agresivo (todas las caras internas). (⌒‿⌒)
        public boolean leavesCulling = false;

        public boolean enableVignette = true;

        // [DELTA] (2026-10-30) LA NIEBLA (docs/plans/niebla-gpu.md). El motor (el pase de pantalla
        // completa) + tres dials de JUGADOR:
        //   fogGpu      = el motor de la niebla. Con el motor apagado, la niebla es la de vanilla,
        //                 exacta; el system property `organellium.fog.pas` PISA esta opcion para el
        //                 A/B y los gametests.
        //   fogStart    = donde empieza la niebla, como fraccion de la distancia de vista.
        //   fogHeight   = la escala de la caida por altura, en bloques (0 = sin caida). Es lo que
        //                 hace que los valles se llenen y las cimas asomen (el efecto "ominoso").
        //   fogOminous  = cuanto de "ominoso" (0 = el aire de vanilla; 1 = muy oscuro y frio).
        public boolean fogGpu = true;
        // [DELTA] (2026-10-31) 0,18 -> 0,70: LA BANDA SE ANCLA A LA FRONTERA REAL, no a un gusto.
        // MEDIDO 31-10: 0,7 x vista = 179 bloques contra una frontera medida de 181-183, y la
        // captura sale sin el escalon de color entre el chunk y el LOD. Con 0,18 (lo que habia) la
        // niebla se comia el paisaje y el LOD quedaba nitido al lado de unos chunks blanqueados.
        // El razonamiento completo (y el precio en la luz de la niebla) esta en `Niebla`. (o_-)
        public float fogStart = 0.70f;
        public float fogHeight = 16.0f;
        public float fogOminous = 0.35f;
        /**
         * [DELTA] (2026-10-30) La referencia de la caida por altura: false = el OJO (la niebla te
         * sigue a ti; el muro de niebla sale al borde de la vista), true = la CAPA (el suelo: el
         * mar de niebla en el valle, pero el horizonte queda mas limpio).
         *
         * <p>**DEFAULT = la CAPA** (decision del General, 30-10: "mar de niebla quedaria
         * interesante").</p>
         */
        public boolean fogCapa = true;

        public boolean useQuadNormalsForShading = false;

        // [DELTA] L2-Vulkan (2026-10-19): RADIO de la luz dinamica/coloreada. Es una perilla de
        // JUGADOR (menu de opciones), no un system property. Default = minimo (32). La escalera
        // valida y el mapeo NO lineal del slider viven en `DynLightRadius`.
        // [DELTA] 2026-10-19: el default BAJA de 32 a 16. Con 32 y la caida cuadratica
        // (`att = (1-d/r)^2`), a 16 bloques todavia queda el 25% de la luz => el charco de una
        // antorcha tiene ~17 bloques de radio, la zona saturada (brillo al techo) es enorme y el
        // suelo se lava a blanco => se lee GRIS ("efecto grisaceo feo" reportado con capturas).
        // En vanilla una antorcha alcanza ~14 bloques. Con 16 el charco es el de una antorcha y,
        // ademas, el slider ahora puede bajar a 8 (antes el minimo era 32: el usuario no tenia
        // salida). Ver `DynLightRadius`.
        public int dynamicLightRadius = 16;
    /**
     * [DELTA] C2b (2026-10-19): escalon de luz de NOCHE (0..3). 0 = vanilla, 3 = negro puro.
     *
     * <p>Es un INDICE de escalera, no un multiplicador: la escalera vive en {@code SkyLuminosity}
     * (neoforge) porque `organellium-api` no puede importar de `organellium-neoforge` (regla 4).
     */
    public int nightLuminosity = 0;
    /** [DELTA] C2b (2026-10-19): escalon de luz de DIA (0..3). 0 = vanilla, 3 = sol eterno. */
    public int dayLuminosity = 0;
    }

    public static class NotificationSettings {
        public boolean hasClearedDonationButton = false;
        public boolean hasSeenDonationPrompt = false;
    }

    public enum GraphicsQuality implements TextProvider {
        DEFAULT("options.gamma.default"),
        FANCY("options.clouds.fancy"),
        FAST("options.clouds.fast");

        private final Component name;

        GraphicsQuality(String name) {
            this.name = Component.translatable(name);
        }

        @Override
        public Component getLocalizedName() {
            return this.name;
        }

        public boolean isFancy(GraphicsStatus graphicsMode) {
            return (this == FANCY) || (this == DEFAULT && (graphicsMode == GraphicsStatus.FANCY || graphicsMode == GraphicsStatus.FABULOUS));
        }
    }

    /**
     * [DELTA] (2026-11-01) EL BUG DE ARRANQUE: `excludeFieldsWithModifiers` REEMPLAZA la lista por
     * defecto de Gson (que excluye `static` y `transient`); no la amplia. Con solo `PRIVATE`, la
     * constante `CONFIG_VERSION` (static final) quedo EXPUESTA: se escribia en el fichero del jugador
     * como `c_o_n_f_i_g__v_e_r_s_i_o_n` y al leerla Gson intentaba asignar un `static final` =>
     * `JsonIOException` => `ExceptionInInitializerError` => **el cliente no arrancaba**. Para
     * cualquiera que hubiera abierto el menu una vez. Se listan los tres explicitos. (x_x)
     */
    static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE, Modifier.STATIC, Modifier.TRANSIENT)
            .create();

    public static OrganelliumOptions load() {
        return load(DEFAULT_FILE_NAME);
    }

    public static OrganelliumOptions load(String name) {
        Path path = getConfigPath(name);
        OrganelliumOptions config;
        boolean resaveConfig = true;

        if (Files.exists(path)) {
            try (FileReader reader = new FileReader(path.toFile())) {
                config = GSON.fromJson(reader, OrganelliumOptions.class);
            } catch (IOException e) {
                throw new RuntimeException("Could not parse config", e);
            } catch (JsonParseException e) {
                // [DELTA] (2026-11-01) `JsonParseException` y NO `JsonSyntaxException`: el segundo no
                // cubre `JsonIOException`, que es el que lanzaba el `static final` (y que mataba el
                // arranque). Un fichero del jugador roto NUNCA puede tumbar el cliente: se cae al
                // default y se deja constancia. (x_x)
                Organellium.logger().error("Could not parse config, will fallback to default settings", e);
                config = new OrganelliumOptions();
                resaveConfig = false;
            }
        } else {
            config = new OrganelliumOptions();
        }

        config.configPath = path;

        // [DELTA] (2026-10-31) LA MIGRACION DE LOS DEFAULTS (ver `configVersion`). Se aplica
        // DESPUES de leer y ANTES de escribir, asi que el fichero del jugador se actualiza solo la
        // primera vez y a partir de ahi manda el. (o_-)
        config.migrar();

        try {
            if(resaveConfig)
                OrganelliumOptions.writeToDisk(config);
        } catch (IOException e) {
            throw new RuntimeException("Couldn't update config file", e);
        }

        return config;
    }

    /**
     * [DELTA] (2026-10-31) LLEVA EL FICHERO A LA VERSION ACTUAL.
     *
     * <p>v0 -&gt; v1 (la niebla): `fogStart` pasa de 0,18/0,55 a <b>0,70</b> (la banda anclada a la
     * frontera real, landmine 70) y el motor (`fogGpu`) queda ENCENDIDO, que es el estado con el
     * que la costura esta medida.</p>
     *
     * <p><b>SOLO TOCA LOS VALORES VIEJOS CONOCIDOS.</b> Un `fogStart` distinto de 0,18 y 0,55 es
     * una eleccion del jugador y se respeta: la migracion arregla el default, no las decisiones.
     * El motor si se enciende siempre en v0 porque "apagado" era el default de la era anterior (y
     * con el apagado no hay niebla unica, solo las dos que se suman). (o_-)</p>
     */
    void migrar() {
        if (configVersion >= CONFIG_VERSION) {
            return;
        }

        if (quality != null) {
            if (quality.fogStart == 0.18f || quality.fogStart == 0.55f) {
                quality.fogStart = 0.70f;
            }

            if (!quality.fogGpu) {
                quality.fogGpu = true;
            }
        }

        configVersion = CONFIG_VERSION;
    }

    private static Path getConfigPath(String name) {
        return ConfigMigrator.handleConfigMigration(name);
    }

    public static void writeToDisk(OrganelliumOptions config) throws IOException {
        if (config.isReadOnly()) {
            throw new IllegalStateException("Config file is read-only");
        }

        Path dir = config.configPath.getParent();

        if (!Files.exists(dir)) {
            Files.createDirectories(dir);
        } else if (!Files.isDirectory(dir)) {
            throw new IOException("Not a directory: " + dir);
        }

        // Use a temporary location next to the config's final destination
        Path tempPath = config.configPath.resolveSibling(config.configPath.getFileName() + ".tmp");

        // Write the file to our temporary location
        Files.writeString(tempPath, GSON.toJson(config));

        // Atomically replace the old config file (if it exists) with the temporary file
        Files.move(tempPath, config.configPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public boolean isReadOnly() {
        return this.readOnly;
    }

    public void setReadOnly() {
        this.readOnly = true;
    }

    public String getFileName() {
        return this.configPath.getFileName().toString();
    }
}
