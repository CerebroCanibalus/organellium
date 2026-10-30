// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.gui;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
import com.google.gson.JsonSyntaxException;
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
        //   fogGpu      = el motor de la niebla (OFF por defecto: con el motor apagado, la niebla es
        //                 la de vanilla, exacta; el system property `organellium.fog.pas` PISA esta
        //                 opcion para el A/B y los gametests).
        //   fogStart    = donde empieza la niebla, como fraccion de la distancia de vista.
        //                 0,75 = Minecraft 1.6 exacto (la niebla empezaba al 75 % de la vista).
        //   fogHeight   = la escala de la caida por altura, en bloques (0 = sin caida). Es lo que
        //                 hace que los valles se llenen y las cimas asomen (el efecto "ominoso").
        //   fogOminous  = cuanto de "ominoso" (0 = el aire de vanilla; 1 = muy oscuro y frio).
        public boolean fogGpu = true;
        // [DELTA] (2026-10-30) 0,55 -> 0,18: la niebla empieza MUCHo mas cerca del jugador (el
        // velo) y se densifica despues. Con 0,55 no se veía hasta la mitad de la vista.
        public float fogStart = 0.18f;
        public float fogHeight = 16.0f;
        public float fogOminous = 0.35f;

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

    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE)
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
            } catch (JsonSyntaxException e) {
                Organellium.logger().error("Could not parse config, will fallback to default settings", e);
                config = new OrganelliumOptions();
                resaveConfig = false;
            }
        } else {
            config = new OrganelliumOptions();
        }

        config.configPath = path;

        try {
            if(resaveConfig)
                OrganelliumOptions.writeToDisk(config);
        } catch (IOException e) {
            throw new RuntimeException("Couldn't update config file", e);
        }

        return config;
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
