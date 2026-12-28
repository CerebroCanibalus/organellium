// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.mixin;

import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.LoadingModList;
import net.neoforged.fml.loading.moddiscovery.ModInfo;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.*;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

import static team.visceral.organellium.Organellium.MODNAME;

/**
 * <a href="https://github.com/CaffeineMC/sodium-fabric/wiki/Configuration-File">Documentation of these options...</a>
 */
@SuppressWarnings("CanBeFinal")
public class MixinConfig {
    private static final Logger LOGGER = LogManager.getLogger(MODNAME + "Config");

    private static final String JSON_KEY_SODIUM_OPTIONS = "organellium:options";

    private final Map<String, MixinOption> options = new HashMap<>();

    private MixinConfig(String domain) {
        // R3: reglas POR DOMINIO. El nombre que llega a getEffectiveOptionForMixin es
        // relativo al `package` de ESTE config (team.visceral.organellium.<domain>.mixin),
        // asi que la tabla depende del dominio. Se generan del arbol (scripts/r3).
        // Un paquete sin regla que lo cubra => el mixin se DESACTIVA con ERROR.
        switch (domain) {
            case "render" -> addRules(RENDER_RULES);
            case "worldgen" -> {
                addRules(WORLDGEN_RULES);
                // [DELTA] (2026-10-30) EL PORT DE FERRITECORE QUEDA INHABILITADO A PROPOSITO.
                // Estaba sin regla, asi que los 8 mixins de `worldgen.mixin.voxeldedup` se
                // descartaban con 8 lineas `ERROR: No rules matched` en CADA arranque y el port
                // entero (BlockStateCacheImpl + VoxelShapeHash + 8 mixins) era codigo muerto.
                // Decision del General: esta mal hecho, se REESCRIBE o se borra. Mientras tanto
                // una regla `false` lo apaga en silencio (sin ERROR) y lo deja a un booleano de
                // distancia el dia que se reescriba. (o_O)
                addMixinRule("voxeldedup", false);
            }
            default -> addRules(GLUE_RULES);
        }

        Pattern replacePattern = Pattern.compile("[^\\w]");

        if (!FMLLoader.getLoadingModList().hasErrors()) {
            for (ModInfo modInfo : FMLLoader.getLoadingModList().getMods()) {
                // Convert anything but alphabets and numbers to _
                String sanitizedModId = replacePattern.matcher(modInfo.getModId()).replaceAll("_");
                this.addMixinRule("modcompat." + sanitizedModId, true);
            }
        }

        this.applyBuiltInCompatOverrides();
    }

    private static boolean isModLoaded(String modId) {
        return LoadingModList.get().getModFileById(modId) != null;
    }

    private static final String[] RENDER_RULES = {
            "client",
            "gui",
            "gui.hooks",
            // [DELTA] MEMORIA (2026-12-12): dedup de heap del cliente (predicados multipart, caches
            // intermedios del horneado de modelos). No es camino GL: aplica con cualquier backend. (o_-)
            "memoria",
            // [DELTA] 2026-10-19: FALTABA. Las reglas son PREFIJOS DE PAQUETE y sin esta entrada
            // cualquier mixin en `render.mixin.lighting` (L1, sombreado de modelo) cae fuera de toda
            // regla => `getEffectiveOptionForMixin` devuelve null => `isMixinEnabled` lo DESCARTA con
            // "No rules matched ... treating as foreign and disabling". Se descubrio cableando L1.
            "lighting",
            // [DELTA] MODULOS (2026-12-19): LIGERO (memo de recursos) y RITMO (lado cliente).
            "ligero",
            "ritmo",
            "model",
            "model.colors",
            "model.quad",
            "options",
            "options.render_layers",
            "post",
            "postprocess",
            "render",
            "render.entity",
            "render.entity.fast_render",
            "render.entity.remove_streams",
            "render.glcache",
            "render.gui",
            "render.gui.font",
            "render.immediate",
            "render.immediate.buffer_builder",
            "render.immediate.buffer_builder.sorting",
            "render.immediate.consumer",
            "render.model",
            "render.world",
            "render.world.sky",
            "shader",
            // [DELTA] LUMINA PERF (2026-12-21): sonda `[fases]` (marcas por frontera del frame).
            // No va bajo "render/..." porque el prefiltro GL apaga esa ruta con backend vulkan. (o_-)
            "sonda",
            // [DELTA] MERMA (2026-12-22): mixins del degradador geometrico (opciones, camara,
            // servidor integrado). Fuera de "render/..." por el mismo prefiltro GL. (o_-)
            "merma",
            "textures",
            "textures.animations.tracking",
            "textures.animations.upload",
            "textures.mipmaps",
            "workarounds.context_creation",
            "workarounds.event_loop",
            "world",
            "world.map",
    };

    private static final String[] WORLDGEN_RULES = {
            "light",
            "server",
            "server.fastnoise",
            // [DELTA] 2026-10-27 S2-M3: el grupo del motor de biomas en device. La regla-prefijo
            // `server` ya lo habilita, pero se pone propia por coherencia con `server.fastnoise`
            // (cada subgrupo con regla propia = apagable independiente y el intent legible). (mu_mu)
            "server.motor",
            "world",
            "world.chunk",
            "worldgen_threading",
    };

    private static final String[] GLUE_RULES = {
            "core",
            // [DELTA] Lenin F0.2: sonda de atascos del hilo server (glue/mixin/benchmark).
            // Sin esta regla el mixin NO se aplica, y el error dice "No rules matched mixin".
            "benchmark",
            // [DELTA] MODULOS (2026-12-19): PUNTUAL (tracker), RITMO (lado comun) y MATE (Mth).
            "pulso",
            "ritmo",
            "mate",
    };

    private void addRules(String[] rules) {
        for (String r : rules) {
            this.addMixinRule(r, true);
        }
    }

    private void applyBuiltInCompatOverrides() {

    }

    private void disableIfModPresent(String modId, String option) {
        if (isModLoaded((modId))) {
            this.applyModOverride(modId, "mixin." + option, false);
        }
    }

    /**
     * Defines a Mixin rule which can be configured by users and other mods.
     * @throws IllegalStateException If a rule with that name already exists
     * @param mixin The name of the mixin package which will be controlled by this rule
     * @param enabled True if the rule will be enabled by default, otherwise false
     */
    private void addMixinRule(String mixin, boolean enabled) {
        String name = getMixinRuleName(mixin);

        if (this.options.putIfAbsent(name, new MixinOption(name, enabled, false)) != null) {
            throw new IllegalStateException("Mixin rule already defined: " + mixin);
        }
    }

    private void readProperties(Properties props) {
        for (Map.Entry<Object, Object> entry : props.entrySet()) {
            String key = (String) entry.getKey();
            String value = (String) entry.getValue();

            MixinOption option = this.options.get(key);

            if (option == null) {
                LOGGER.warn("No configuration key exists with name '{}', ignoring", key);
                continue;
            }

            boolean enabled;

            if (value.equalsIgnoreCase("true")) {
                enabled = true;
            } else if (value.equalsIgnoreCase("false")) {
                enabled = false;
            } else {
                LOGGER.warn("Invalid value '{}' encountered for configuration key '{}', ignoring", value, key);
                continue;
            }

            option.setEnabled(enabled, true);
        }
    }

    private void applyModOverrides() {
        // Example of how to put overrides into the mods.toml file:
        // ...
        // [[mods]]
        // modId="examplemod"
        // [mods."sodium:options"]
        // "features.chunk_rendering"=false
        // ...
        for (var meta : LoadingModList.get().getMods()) {
            meta.getConfigElement(JSON_KEY_SODIUM_OPTIONS).ifPresent(overridesObj -> {
                if (overridesObj instanceof Map overrides && overrides.keySet().stream().allMatch(key -> key instanceof String)) {
                    overrides.forEach((key, value) -> {
                        this.applyModOverride(meta.getModId(), (String)key, value);
                    });
                } else {
                    LOGGER.warn("Mod '{}' contains invalid " + MODNAME + " option overrides, ignoring", meta.getModId());
                }
            });
        }
    }

    private void applyModOverride(String modid, String name, Object value) {
        MixinOption option = this.options.get(name);

        if (option == null) {
            LOGGER.warn("Mod '{}' attempted to override option '{}', which doesn't exist, ignoring", modid, name);
            return;
        }

        if (!(value instanceof Boolean enabled)) {
            LOGGER.warn("Mod '{}' attempted to override option '{}' with an invalid value, ignoring", modid, name);
            return;
        }

        // disabling the option takes precedence over enabling
        if (!enabled && option.isEnabled()) {
            option.clearModsDefiningValue();
        }

        if (!enabled || option.isEnabled() || option.getDefiningMods().isEmpty()) {
            option.addModOverride(enabled, modid);
        }
    }

    /**
     * Returns the effective option for the specified class name. This traverses the package path of the given mixin
     * and checks each root for configuration rules. If a configuration rule disables a package, all mixins located in
     * that package and its children will be disabled. The effective option is that of the highest-priority rule, either
     * a enable rule at the end of the chain or a disable rule at the earliest point in the chain.
     *
     * @return Null if no options matched the given mixin name, otherwise the effective option for this Mixin
     */
    public MixinOption getEffectiveOptionForMixin(String mixinClassName) {
        int lastSplit = 0;
        int nextSplit;

        MixinOption rule = null;

        while ((nextSplit = mixinClassName.indexOf('.', lastSplit)) != -1) {
            String key = getMixinRuleName(mixinClassName.substring(0, nextSplit));

            MixinOption candidate = this.options.get(key);

            if (candidate != null) {
                rule = candidate;

                if (!rule.isEnabled()) {
                    return rule;
                }
            }

            lastSplit = nextSplit + 1;
        }

        return rule;
    }

    /**
     * Loads the configuration file from the specified location. If it does not exist, a new configuration file will be
     * created. The file on disk will then be updated to include any new options.
     */
    public static MixinConfig load(File file, String domain) {
        if (!file.exists()) {
            try {
                writeDefaultConfig(file);
            } catch (IOException e) {
                LOGGER.warn("Could not write default configuration file", e);
            }

            MixinConfig config = new MixinConfig(domain);
            config.applyModOverrides();

            return config;
        }

        Properties props = new Properties();

        try (FileInputStream fin = new FileInputStream(file)){
            props.load(fin);
        } catch (IOException e) {
            throw new RuntimeException("Could not load config file", e);
        }

        MixinConfig config = new MixinConfig(domain);
        config.readProperties(props);
        config.applyModOverrides();

        return config;
    }

    private static void writeDefaultConfig(File file) throws IOException {
        File dir = file.getParentFile();

        if (!dir.exists()) {
            if (!dir.mkdirs()) {
                throw new IOException("Could not create parent directories");
            }
        } else if (!dir.isDirectory()) {
            throw new IOException("The parent file is not a directory");
        }

        try (Writer writer = new FileWriter(file)) {
            writer.write("# This is the configuration file for " + MODNAME + ".\n");
            writer.write("#\n");
            writer.write("# You can find information on editing this file and all the available options here:\n");
            writer.write("# https://github.com/CaffeineMC/sodium-fabric/wiki/Configuration-File\n");
            writer.write("#\n");
            writer.write("# By default, this file will be empty except for this notice.\n");
        }
    }

    private static String getMixinRuleName(String name) {
        return "mixin." + name;
    }

    public int getOptionCount() {
        return this.options.size();
    }

    public int getOptionOverrideCount() {
        return (int) this.options.values()
                .stream()
                .filter(MixinOption::isOverridden)
                .count();
    }
}
