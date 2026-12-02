// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.options.structure;

import team.visceral.organellium.api.OrganelliumConstants;
import net.minecraft.resources.ResourceLocation;
import team.visceral.organellium.api.options.OptionIdentifier;

public final class StandardOptions {
    public static class Group {
        public static final ResourceLocation RENDERING = ResourceLocation.fromNamespaceAndPath("minecraft", "rendering");
        public static final ResourceLocation WINDOW = ResourceLocation.fromNamespaceAndPath("minecraft", "window");
        public static final ResourceLocation INDICATORS = ResourceLocation.fromNamespaceAndPath("minecraft", "indicators");
        public static final ResourceLocation GRAPHICS = ResourceLocation.fromNamespaceAndPath("minecraft", "graphics");
        public static final ResourceLocation MIPMAPS = ResourceLocation.fromNamespaceAndPath("minecraft", "mipmaps");
        public static final ResourceLocation DETAILS = ResourceLocation.fromNamespaceAndPath("minecraft", "details");
        public static final ResourceLocation CHUNK_UPDATES = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "chunk_updates");
        public static final ResourceLocation RENDERING_CULLING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "rendering_culling");
        public static final ResourceLocation CPU_SAVING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "cpu_saving");
        public static final ResourceLocation SORTING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "sorting");
        public static final ResourceLocation LIGHTING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "lighting");
        public static final ResourceLocation WORLDGEN = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen");
        /**
         * [DELTA] (2026-10-31) EL LOD EXPERIMENTAL, en su PROPIA seccion dentro de Worldgen.
         *
         * <p>Va en un grupo aparte (y no dentro del de worldgen) por dos motivos: es lo unico de la
         * pagina que cambia lo que se VE y no lo que se genera, y su interruptor es el que decide si
         * se enciende un subsistema entero. Mezclarlo con el motor del worldgen hacia creer que son
         * la misma cosa. (o_-)</p>
         */
        public static final ResourceLocation WORLDGEN_LOD = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_lod");
    }

    public static class Pages {
        public static final OptionIdentifier<Void> GENERAL = OptionIdentifier.create(OrganelliumConstants.MODID, "general");
        public static final OptionIdentifier<Void> QUALITY = OptionIdentifier.create(OrganelliumConstants.MODID, "quality");
        public static final OptionIdentifier<Void> PERFORMANCE = OptionIdentifier.create(OrganelliumConstants.MODID, "performance");
        public static final OptionIdentifier<Void> ADVANCED = OptionIdentifier.create(OrganelliumConstants.MODID, "advanced");
        public static final OptionIdentifier<Void> WORLDGEN = OptionIdentifier.create(OrganelliumConstants.MODID, "worldgen");
        // [DELTA] LUMINA (2026-10-21): la pagina del motor de iluminacion.
        public static final OptionIdentifier<Void> LUMINA = OptionIdentifier.create(OrganelliumConstants.MODID, "lumina");
    }

    public static class Option {
        public static final ResourceLocation RENDER_DISTANCE = ResourceLocation.fromNamespaceAndPath("minecraft", "render_distance");
        public static final ResourceLocation SIMULATION_DISTANCE = ResourceLocation.fromNamespaceAndPath("minecraft", "simulation_distance");
        public static final ResourceLocation BRIGHTNESS = ResourceLocation.fromNamespaceAndPath("minecraft", "brightness");
        public static final ResourceLocation GUI_SCALE = ResourceLocation.fromNamespaceAndPath("minecraft", "gui_scale");
        public static final ResourceLocation FULLSCREEN = ResourceLocation.fromNamespaceAndPath("minecraft", "fullscreen");
        public static final ResourceLocation FULLSCREEN_RESOLUTION = ResourceLocation.fromNamespaceAndPath("minecraft", "fullscreen_resolution");
        public static final ResourceLocation VSYNC = ResourceLocation.fromNamespaceAndPath("minecraft", "vsync");
        public static final ResourceLocation MAX_FRAMERATE = ResourceLocation.fromNamespaceAndPath("minecraft", "max_frame_rate");
        public static final ResourceLocation VIEW_BOBBING = ResourceLocation.fromNamespaceAndPath("minecraft", "view_bobbing");
        public static final ResourceLocation ATTACK_INDICATOR = ResourceLocation.fromNamespaceAndPath("minecraft", "attack_indicator");
        public static final ResourceLocation AUTOSAVE_INDICATOR = ResourceLocation.fromNamespaceAndPath("minecraft", "autosave_indicator");
        public static final ResourceLocation GRAPHICS_MODE = ResourceLocation.fromNamespaceAndPath("minecraft", "graphics_mode");
        public static final ResourceLocation CLOUDS = ResourceLocation.fromNamespaceAndPath("minecraft", "clouds");
        public static final ResourceLocation WEATHER = ResourceLocation.fromNamespaceAndPath("minecraft", "weather");
        public static final ResourceLocation LEAVES = ResourceLocation.fromNamespaceAndPath("minecraft", "leaves");
        public static final ResourceLocation LEAVES_CULLING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "leaves_culling");
        public static final ResourceLocation PARTICLES = ResourceLocation.fromNamespaceAndPath("minecraft", "particles");
        public static final ResourceLocation SMOOTH_LIGHT = ResourceLocation.fromNamespaceAndPath("minecraft", "smooth_lighting");
        public static final ResourceLocation BIOME_BLEND = ResourceLocation.fromNamespaceAndPath("minecraft", "biome_blend");
        public static final ResourceLocation ENTITY_DISTANCE = ResourceLocation.fromNamespaceAndPath("minecraft", "entity_distance");
        public static final ResourceLocation ENTITY_SHADOWS = ResourceLocation.fromNamespaceAndPath("minecraft", "entity_shadows");
        public static final ResourceLocation VIGNETTE = ResourceLocation.fromNamespaceAndPath("minecraft", "vignette");
        public static final ResourceLocation MIPMAP_LEVEL = ResourceLocation.fromNamespaceAndPath("minecraft", "mipmap_levels");
        public static final ResourceLocation CHUNK_UPDATE_THREADS = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "chunk_update_threads");
        public static final ResourceLocation DEFFER_CHUNK_UPDATES = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "defer_chunk_updates");
        public static final ResourceLocation BLOCK_FACE_CULLING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "block_face_culling");
        public static final ResourceLocation COMPACT_VERTEX_FORMAT = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "compact_vertex_format");
        public static final ResourceLocation FOG_OCCLUSION = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "fog_occlusion");
        public static final ResourceLocation ENTITY_CULLING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "entity_culling");
        public static final ResourceLocation ANIMATE_VISIBLE_TEXTURES = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "animate_only_visible_textures");
        public static final ResourceLocation NO_ERROR_CONTEXT = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "no_error_context");
        public static final ResourceLocation PERSISTENT_MAPPING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "persistent_mapping");
        public static final ResourceLocation CPU_FRAMES_AHEAD = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "cpu_render_ahead_limit");
        public static final ResourceLocation TRANSLUCENT_FACE_SORTING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "translucent_face_sorting");
        // [DELTA] 2026-10-22: el analizador NONE/STATIC/DYNAMIC del backend Vulkan (perilla de
        // jugador; ver TranslucentSortVulkan). (^-^)
        public static final ResourceLocation TRANSLUCENT_QUAD_ANALYZER = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "translucent_quad_analyzer");
        public static final ResourceLocation USE_QUAD_NORMALS_FOR_LIGHTING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "use_quad_normals_for_lighting");
        public static final ResourceLocation RENDER_PASS_OPTIMIZATION = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "render_pass_optimization");
        // [DELTA] L2-Vulkan (2026-10-19): radio de la luz dinamica/coloreada (perilla de jugador).
        public static final ResourceLocation DYNAMIC_LIGHT_RADIUS = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "dynamic_light_radius");
        // [DELTA] C2b (2026-10-19): las DOS escaleras de luz de CIELO (perillas de jugador, 4 pasos
        // cada una). Son UNA sola cosa: dia y noche son las dos mitades del mismo termino. La escalera
        // concreta vive en `SkyLuminosity` (neoforge) porque este modulo no puede importar de alla.
        public static final ResourceLocation NIGHT_LUMINOSITY = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "night_luminosity");
        public static final ResourceLocation DAY_LUMINOSITY = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "day_luminosity");
        // Seccion Worldgen del menu de opciones (2026-10-08) - opciones de motor.
        public static final ResourceLocation WORLDGEN_ENGINE_MOTOR = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_engine_motor");

    /** [DELTA] (2026-10-29) EL MOTOR: MARX (CPU) o LENIN (GPU). Dos valores, no un booleano. */
    public static final ResourceLocation WORLDGEN_ENGINE = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_engine");

    /** [DELTA] (2026-10-29) Hilos y mejoras visuales del worldgen (por motor). */
    public static final ResourceLocation WORLDGEN_HILOS_MARX = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_hilos_marx");
    public static final ResourceLocation WORLDGEN_HILOS_LENIN = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_hilos_lenin");
    public static final ResourceLocation WORLDGEN_BIOMAS_FRANJA = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_biomas_franja");
    public static final ResourceLocation WORLDGEN_BIOMAS_DITHER = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_biomas_dither");
    public static final ResourceLocation WORLDGEN_BIOMAS_CORONA = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_biomas_corona");
    public static final ResourceLocation WORLDGEN_OCEANOS_PROFUNDIDAD = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_oceanos_profundidad");
    public static final ResourceLocation WORLDGEN_OCEANOS_TRANSICION = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_oceanos_transicion");
        public static final ResourceLocation WORLDGEN_RUST_SURFACE = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_rust_surface");
        public static final ResourceLocation WORLDGEN_FAST_NOISE = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_fast_noise");
        public static final ResourceLocation WORLDGEN_SMOOTH_SENDING = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_smooth_sending");
        /**
         * [DELTA] (2026-10-31) EL LOD EXPERIMENTAL (el terreno lejano por voxels).
         *
         * <p>Default APAGADO: el subsistema esta en rewrite (Voxy, V0-V4) y todavia no tiene
         * objetivo visual cerrado. Encendido dibuja el anillo lejano desde el almacen de voxels.
         * (o_-)</p>
         */
        public static final ResourceLocation WORLDGEN_LOD_EXPERIMENTAL = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "worldgen_lod_experimental");
        // [DELTA] LUMINA (2026-10-21): las cuatro perillas del motor de iluminacion.
        public static final ResourceLocation LUMINA_ENGINE = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "lumina_engine");
        public static final ResourceLocation LUMINA_RESOLUTION = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "lumina_resolution");
        public static final ResourceLocation LUMINA_ENTITY_SHADOWS = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "lumina_entity_shadows");
        public static final ResourceLocation LUMINA_BLOCK_SHADOWS = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "lumina_block_shadows");
    // [DELTA] LUMINA PERF (2026-12-02): el ALCANCE del campo de luz (16/20/24 secciones = +-128/160/192
    // bloques). Es la palanca de memoria del atlas (67/131/226 MB) y va aparte de la resolucion, que es
    // otra cosa: la resolucion dice con que finura se muestrea DENTRO de la caja.
    public static final ResourceLocation LUMINA_BOX = ResourceLocation.fromNamespaceAndPath(OrganelliumConstants.MODID, "lumina_box");
    }
}
