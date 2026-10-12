// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin;

import net.neoforged.fml.ModLoadingIssue;
import team.visceral.organellium.impl.OrganelliumPreLaunch;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.moddiscovery.ModFile;
import net.neoforged.fml.loading.moddiscovery.ModFileInfo;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.organellium.impl.asm.AnnotationProcessingEngine;
import team.visceral.organellium.impl.config.ConfigMigrator;
import team.visceral.organellium.impl.integrity.MixinTaintDetector;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static team.visceral.organellium.impl.Organellium.MODNAME;

@SuppressWarnings("unused")
public class MixinPlugin implements IMixinConfigPlugin {
    private static final String MOD_ID = "organellium";
    private static final String MIXIN_PACKAGE_ROOT = "team.visceral.organellium.impl.mixin.";

    private final Logger logger = LogManager.getLogger(MODNAME);
    private MixinConfig config;

    @Override
    public void onLoad(String mixinPackage) {
        try {
            this.config = MixinConfig.load(ConfigMigrator.handleConfigMigration("organellium-mixins.properties").toFile());
        } catch (Exception e) {
            throw new RuntimeException("Could not load configuration file for " + MODNAME, e);
        }

        // [DELTA] M2 (2026-10-12): trazabilidad one-shot del backend. Aparece SIEMPRE en el
        // log: con gl se ve "gl" aqui y en vulkanmod.mixins.json; el flag nunca-llegado y el
        // no-efecto quedan distinguibles (leccion de los 23 flags).
        this.logger.info("[VulkanBackend] organellium.render.backend={} (con vulkan se apagan los mixins del camino GL)",
                System.getProperty("organellium.render.backend", "gl"));

        this.logger.info("Loaded configuration file for " + MODNAME + ": {} options available, {} override(s) found",
                this.config.getOptionCount(), this.config.getOptionOverrideCount());

        OrganelliumPreLaunch.onPreLaunch();

        MixinTaintDetector.initialize();

        // Detect known bypasses of the taint detector
        try {
            // https://github.com/dima-dencep/NanoLiveConfig/commit/841e17eacca2d3a1e12b025fc490f392d202ea73
            if(MixinService.getService().getBytecodeProvider().getClassNode("net.caffeinemc.caffeineconfig.AdvancedEmbeddiumHackery") != null) {
                FMLLoader.getLoadingModList().getModLoadingIssues().add(ModLoadingIssue.error("Rubidium/Embeddium Extra by dima_dencep hacks Embeddium-derived mods to prevent accurate detection of mods causing game issues, it is not supported"));
            }
        } catch (ClassNotFoundException | IOException ignored) {
            // no problem
        }
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    /**
     * [DELTA] Mixins gateados por flag de runtime: FQN -> flag.
     *
     * <p>shouldApplyMixin() los consulta Y los loguea. Sin esta senal, un resultado
     * NEUTRAL y "el mixin nunca se aplico" son INDISTINGUIBLES en el log - que es
     * exactamente el modo de fallo que ya nos quemo con los 23 flags que no se
     * reenviaban (ver AGENTS.md, BUG SISTEMICO DE FLAGS). El A/B parsea la linea
     * [MixinGate] para DEMOSTRAR que el tratamiento se aplico (o no).</p>
     */
    private static final Map<String, String> FLAG_GATED_MIXINS = Map.of(
            "team.visceral.organellium.impl.mixin.features.server.SurfaceRulesContextMixin",
            "organellium.surface.noAllocBiome",
            "team.visceral.organellium.impl.mixin.core.world.chunk.PalettedContainerWriteLockMixin",
            "organellium.section.lock",
            // W4.0 sonda de luz (2026-10-08): timer del BFS real + su batch.
            "team.visceral.organellium.impl.mixin.features.light.LightEngineStatsMixin",
            "organellium.light.stats",
            "team.visceral.organellium.impl.mixin.features.light.ThreadedLevelLightEngineStatsMixin",
            "organellium.light.stats",
            // W4.1 ataque 3 (2026-10-08): corte del batch 1000 -> batchSize.
            "team.visceral.organellium.impl.mixin.features.light.LightEngineBatchSplitMixin",
            "organellium.light.batchSplit",
            // W4.1 gate de diseno 2a (2026-10-08): probe de hit/miss de getLayer.
            "team.visceral.organellium.impl.mixin.features.light.LightLayerProbeMixin",
            "organellium.light.layerProbe",
            // LUX-1.1 (ADR 0013, 2026-10-08): seeding de cielo columnar.
            "team.visceral.organellium.impl.mixin.features.light.SkyLightSeedingMixin",
            "organellium.lux.skySeeding",
            // LUX-1.G0 (ADR 0013, 2026-10-08): procedencia de enqueues (2 mixins:
            // contexto en SkyLightEngine + counters en LightEngine base).
            "team.visceral.organellium.impl.mixin.features.light.LightProvenanceContextMixin",
            "organellium.lux.skyProbe",
            "team.visceral.organellium.impl.mixin.features.light.LightProvenanceCountMixin",
            "organellium.lux.skyProbe");

    /**
     * [DELTA] Gate por flag de runtime. Loguea SIEMPRE (aplicado o no): sin esta senal, un
     * resultado NEUTRAL y "el mixin nunca se aplico" son indistinguibles.
     *
     * <p><b>OJO: el gate efectivo vive aca (getMixins), NO en shouldApplyMixin.</b> Los
     * mixins que el plugin agrega via getMixins() no pasan por shouldApplyMixin -
     * verificado 2026-09-21: la linea [MixinGate] puesta ahi jamas aparecio, y los dos A/B
     * de S1 dieron "neutral" con AMBOS lados corriendo el mixin (codigo identico). Es la
     * misma clase de bug que los 23 flags, un piso mas arriba.</p>
     */
    private boolean isFlagGateEnabled(String mixin) {
        String flag = FLAG_GATED_MIXINS.get(MIXIN_PACKAGE_ROOT + mixin);
        if (flag == null) {
            return true;
        }
        boolean on = Boolean.getBoolean(flag);
        String simple = mixin.substring(mixin.lastIndexOf('.') + 1);
        this.logger.info("[MixinGate] {} {} (flag {}={})",
                simple, on ? "APLICADO" : "NO APLICADO", flag, on);
        return on;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        // El gate por flag vive en getMixins() -> isFlagGateEnabled. Aca no se puede gatear:
        // los mixins agregados por el plugin via getMixins() no pasan por este metodo.
        return true;
    }

    private boolean isMixinEnabled(String mixin) {
        MixinOption option = this.config.getEffectiveOptionForMixin(mixin);

        if (option == null) {
            // Missing modcompat options are fine
            if(!mixin.startsWith("modcompat.")) {
                this.logger.error("No rules matched mixin '{}', treating as foreign and disabling!", mixin);
            }

            return false;
        }

        if (option.isOverridden()) {
            String source = "[unknown]";

            if (option.isUserDefined()) {
                source = "user configuration";
            } else if (option.isModDefined()) {
                source = "mods [" + String.join(", ", option.getDefiningMods()) + "]";
            }

            if (option.isEnabled()) {
                this.logger.warn("Force-enabling mixin '{}' as rule '{}' (added by {}) enables it", mixin,
                        option.getName(), source);
            } else {
                this.logger.warn("Force-disabling mixin '{}' as rule '{}' (added by {}) disables it and children", mixin,
                        option.getName(), source);
            }
        }

        return option.isEnabled();
    }
    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {

    }

    private static String mixinClassify(Path baseFolder, Path path) {
        try {
            String className = baseFolder.relativize(path).toString().replace('/', '.').replace('\\', '.');
            return className.substring(0, className.length() - 6);
        } catch(RuntimeException e) {
            throw new IllegalStateException("Error relativizing " + path + " to " + baseFolder, e);
        }
    }

    @Override
    public List<String> getMixins() {
        ModFileInfo modFileInfo = FMLLoader.getLoadingModList().getModFileById(MOD_ID);

        if (modFileInfo == null) {
            // Probably a load error
            logger.error("Could not find organellium mod, there is likely a dependency error. Skipping mixin application.");
            return null;
        }

        ModFile modFile = modFileInfo.getFile();
        // FASE 2.6: worldgen-threading mixins apply on dedicated server too.
        // Render-only mixins (features/render/, core/render/) are skipped via isClient check.
        boolean isClient = FMLLoader.getDist() == Dist.CLIENT;
        Set<Path> rootPaths = new HashSet<>();
        // This allows us to see it from multiple sourcesets if need be.
        for (String basePackage : new String[] { "core", "features", "modcompat", "workarounds" }) {
            Path mixinPackagePath = modFile.findResource("team", "visceral", "organellium", "impl", "mixin", basePackage);
            if (Files.exists(mixinPackagePath)) {
                rootPaths.add(mixinPackagePath.getParent().toAbsolutePath());
            }
        }

        Set<String> possibleMixinClasses = new HashSet<>();
        for (Path rootPath : rootPaths) {
            try (Stream<Path> mixinStream = Files.find(rootPath, Integer.MAX_VALUE, (path, attrs) -> attrs.isRegularFile() && path.getFileName().toString().endsWith(".class"))) {
                mixinStream
                        .map(Path::toAbsolutePath)
                        .filter(MixinClassValidator::isMixinClass)
                        // Skip render-only mixins on dedicated server.
                        .filter(path -> isClient || !isRenderOnlyMixin(path, rootPath))
                        // [DELTA] M2: con backend=vulkan, apagar el camino GL (Volcanic
                        // reemplaza todo el renderer - doble dueno de un target = crash).
                        .filter(path -> !isVulkanBackend() || !isGlPathMixin(path, rootPath))
                        .map(path -> mixinClassify(rootPath, path))
                        .filter(this::isMixinEnabled)
                        .filter(this::isFlagGateEnabled)
                        .forEach(possibleMixinClasses::add);
            } catch (IOException e) {
                e.printStackTrace();
            }
        }

        List<String> result = new ArrayList<>(possibleMixinClasses);
        // [DELTA] Diagnostico inequivoco: sin esto, "el mixin no se aplico" y "el mixin no
        // estaba en la lista" son indistinguibles. OJO: `result` guarda nombres RELATIVOS
        // (features.server.X, ver mixinClassify), no FQNs -> hay que sustraer el prefijo.
        for (Map.Entry<String, String> e : FLAG_GATED_MIXINS.entrySet()) {
            String fqn = e.getKey();
            String relative = fqn.substring(MIXIN_PACKAGE_ROOT.length());
            String simple = fqn.substring(fqn.lastIndexOf('.') + 1);
            this.logger.info("[MixinGate] {} en lista final: {} (flag {}={})",
                    simple, result.contains(relative), e.getValue(),
                    Boolean.getBoolean(e.getValue()));
        }
        this.logger.info("Mixin list: {} clase(s)", result.size());
        return result;
    }

    /**
     * Returns true if the mixin lives in a render-only package (core/render/* or features/render/*).
     * These touch OpenGL / client-only classes and must NOT load on dedicated server.
     */
    private static boolean isRenderOnlyMixin(Path classPath, Path rootPath) {
        Path relative = rootPath.relativize(classPath);
        String relativeStr = relative.toString().replace('\\', '/');
        return relativeStr.startsWith("core/render/")
                || relativeStr.startsWith("features/render/")
                || relativeStr.startsWith("core/gui/")
                || relativeStr.startsWith("features/gui/");
    }

    /**
     * [DELTA] M2 (2026-10-12): true si el backend efectivo es vulkan (flag de sesion
     * organellium.render.backend, default gl = status quo).
     */
    private static boolean isVulkanBackend() {
        return "vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "gl"));
    }

    /**
     * [DELTA] M2: prefijos del camino GL que pelearian con el renderer Vulkan de Volcanic
     * (reemplazo TOTAL de las rutas de render). Es el set server-safe de isRenderOnlyMixin
     * MAS model/textures/gui-options/post/shader/workarounds-de-contexto. NO incluye
     * light/worldgen_threading/server/world-biome: son comunes y no tocan el pipeline de
     * render. Si un mixin conflictivo aparece en el smoke, se anade aca (iteracion empirica).
     */
    private static final String[] VULKAN_OFF_PREFIXES = {
            "core/render/", "core/gui/", "core/model/", "core/postprocess/",
            "features/render/", "features/gui/", "features/model/", "features/options/",
            "features/post/", "features/shader/", "features/textures/",
            "workarounds/context_creation/", "workarounds/event_loop/"
    };

    private static boolean isGlPathMixin(Path classPath, Path rootPath) {
        Path relative = rootPath.relativize(classPath);
        String relativeStr = relative.toString().replace('\\', '/');
        for (String prefix : VULKAN_OFF_PREFIXES) {
            if (relativeStr.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {

    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if(targetClassName.startsWith("team.visceral.organellium.")) {
            AnnotationProcessingEngine.processClass(targetClass);
        }
    }
}
