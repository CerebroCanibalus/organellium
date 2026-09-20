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

    /** [DELTA] S1 SURFACE: FQN del mixin que reemplaza SurfaceRules$Context.updateY. */
    private static final String SURFACE_NO_ALLOC_MIXIN =
            "team.visceral.organellium.impl.mixin.features.server.SurfaceRulesContextMixin";

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        // [DELTA] S1 SURFACE: kill switch REAL. Con el flag OFF el mixin NO se aplica, asi el
        // baseline del A/B es vanilla puro (no una reimplementacion nuestra de updateY).
        // Ver SurfaceLazyBiomeSupplier para el diagnostico.
        if (SURFACE_NO_ALLOC_MIXIN.equals(mixinClassName)) {
            return Boolean.getBoolean("organellium.surface.noAllocBiome");
        }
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
                        .map(path -> mixinClassify(rootPath, path))
                        .filter(this::isMixinEnabled)
                        .forEach(possibleMixinClasses::add);
            } catch (IOException e) {
                e.printStackTrace();
            }
        }

        return new ArrayList<>(possibleMixinClasses);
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
