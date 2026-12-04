// [DELTA] Organellium (2026-10-14): campo `aaLevel` (la escalera de AA del renderer unificado).
// El marcador faltaba en la CABECERA (estaba solo en el cuerpo) => invisibles para gen_modules.py
// hasta que el gate paso a comparacion EXACTA (2026-10-22). (o_O)
package net.vulkanmod.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.vulkanmod.config.video.VideoModeManager;
import net.vulkanmod.config.video.VideoModeSet;

import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

public class Config {
    public int frameQueueSize = 2;
    public VideoModeSet.VideoMode videoMode = VideoModeManager.getFirstAvailable().getVideoMode();
    public boolean windowedFullscreen = false;
    public int performancePreset = PerformancePreset.BALANCED.id;
    public int chunkUploadsPerFrame = PerformancePreset.BALANCED.chunkUploadsPerFrame;
    public boolean adaptiveChunkUploads = true;
    public boolean chunkFadeIn = true;
    public int renderScale = RenderScale.DEFAULT;
    public int vsrPreset = VsrPreset.OFF.id;
    public int vsrBackend = 0;
    public float vsrSharpness = 0.0f;
    public boolean vsrDebug = false;

    public boolean disableHiDPI = false;

    public int advCulling = 2;

    public boolean indirectDraw = true;
    /**
     * [DELTA] (2026-10-31) EL CULL DEL LOD, ENCENDIDO POR DEFECTO.
     *
     * <p>Estaba en `false` y por eso la oclusion con la Hi-Z NO corria ni en nuestras capturas: las
     * celdas tapadas se pagaban enteras (vertices, comandos y fragmentos). Es ademas lo que produce
     * la COBERTURA MEDIDA (`lod_cull.csh` escribe el area en pantalla de cada celda), que es el dato
     * con el que el arbol del LOD decide el nivel. `-Dorganellium.lod.cull=false` lo apaga (ver
     * `Config.load`, que hace que la propiedad mande sobre el fichero). (o_O)</p>
     */
    public boolean lodGpuCulling = true;
    public boolean lodDepthSnapshot = true;

    public boolean uniqueOpaqueLayer = true;
    public boolean entityCulling = true;
    public boolean blockEntityCulling = true;
    public boolean leavesCulling = true;
    public int particleCulling = 2;
    public int device = -1;

    public int ambientOcclusion = 1;
    public boolean textureAnimations = true;
    public boolean ctmEnabled = true;
    public boolean citEnabled = true;

    public boolean shadersEnabled = false;
    public String selectedShader = "off";

    public boolean isCamille() {
        return "radiance".equals(selectedShader) && !net.vulkanmod.render.sodium.SodiumShaderBridge.isActive();
    }

    public boolean shadowsEnabled = true;
    public int shadowQuality = 2;
    public int shadowDistance = 48;
    public boolean entityShadows = true;
    public boolean coloredShadows = true;
    public boolean optimizedShadows = true;

    public int aaMode = 1;

    // [DELTA 2026-10-14] AA del renderer unificado (menu grafico). Escalera final:
    // 0=Off, 1=Bajo (MSAA 2x + GAA seleccion), 2=Alto (MSAA 4x + GAA seleccion).
    // Los ids viejos (SSAA 1..5, MSAA 6..7) se migran con AaOptions.normalize().
    // Leido por frame via AaOptions.mode(); orden del menu en Options.java;
    // diseno + diagnostico en docs/architecture/aa-gaussian.md.
    // [DELTA] Organellium (2026-11-01) EL DEFAULT DEL AA: **2 = Medio (MorphAA: SMAA+FXAA)**.
    // Ni 0 (Off) ni 3 (Alto = MSAA 8x).
    //
    // POR QUE (el General, 01-11): "quítame esa mamada [del MSAA]; nada más usamos el FXAA para
    // los tests (AA medio) porque es el aceptado como mejor".
    //
    // Y hay una razon TECNICA de peso: con MSAA, el resolve del depth lo hace Vulkan con el
    // PROMEDIO de las muestras => la niebla leia una profundidad promediada => en el borde de un
    // bloque la niebla creia que el pixel estaba en la lejania => "el fog no se aplica igual a los
    // bloques que al resto del rendering". Sin MSAA la profundidad es EXACTA (una muestra por
    // pixel) y la niebla cae igual en todo (el sistema de profundidad dice la regla:
    // net/vulkanmod/vulkan/depth/SistemaProfundidad.java).
    public int aaLevel = 2;

    public boolean glassReflections = true;
    public boolean pbrDebugNormals = false;

    public float horizonFog = 1.0f;

    public boolean windEnabled = true;
    public float windStrength = 1.0f;

    public void write() {

        Path parent = CONFIG_PATH.getParent();
        if(parent != null && !Files.exists(parent)) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                System.err.println("[VulkanMod] Failed to create config directory: " + parent + " - " + e.getMessage());
                return;
            }
        }

        try {
            Files.write(CONFIG_PATH, Collections.singleton(GSON.toJson(this)));
        } catch (IOException e) {
            System.err.println("[VulkanMod] Failed to write config: " + CONFIG_PATH + " - " + e.getMessage());
        }
    }

    private static Path CONFIG_PATH;

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE)
            .create();

    public static Config load(Path path) {
        Config config;
        Config.CONFIG_PATH = path;

        if (Files.exists(path)) {
            try (FileReader fileReader = new FileReader(path.toFile())) {
                config = GSON.fromJson(fileReader, Config.class);
            }
            catch (IOException exception) {
                throw new RuntimeException(exception.getMessage());
            }
        }
        else {
            config = null;
        }

        // [DELTA] (2026-10-31) EL CULL DEL LOD SE ENCIENDE POR PROPIEDAD, Y ES OPT-OUT.
        //
        // Cambiar el valor por defecto del campo NO basta: `GSON.fromJson` escribe encima con lo que
        // diga el fichero, asi que un `config.json` viejo (con `"lodGpuCulling": false`) apaga el cull
        // para siempre. MEDIDO 31-10, en la primera corrida de la cobertura: el `config.json` del
        // banco decia `false` y el log salio con `cob=0` — la medida no llegaba porque el compute no
        // corria, y nada lo decia. (x_x)
        //
        // Por eso el campo pasa a ser OPT-OUT: encendido salvo que se pida lo contrario. No hay
        // opcion de menu que lo escriba (no esta en `Options`), asi que no se pierde nada; y para un
        // A/B sigue estando `-Dorganellium.lod.cull=false`. (o_-)
        if (config != null) {
            String cull = System.getProperty("organellium.lod.cull");

            config.lodGpuCulling = cull == null || cull.isEmpty()
                    || !"false".equalsIgnoreCase(cull);
        }

        return config;
    }
}
