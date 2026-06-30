package team.visceral.organellium.impl.cauce.compat;

import net.neoforged.fml.ModList;
import team.visceral.organellium.impl.Organellium;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Detects mods known to conflict with the Cauce Chunk Renderer and decides whether
 * the feature should be automatically disabled.
 *
 * <p>The detection is conservative: any mod that replaces {@code ClientChunkCache},
 * replaces the chunk render pipeline, or deeply modifies the client light engine is
 * treated as <em>blocking</em>. Shader mods are treated as <em>warning</em> because
 * they usually coexist, but may disable some Cauce optimisations.</p>
 *
 * <p>Users can override blocking detection with {@code -Dorganellium.cauce.force=true}.
 * This is intended for testing only and is logged loudly.</p>
 */
public final class CauceCompatibilityManager {
    private static final List<KnownMod> KNOWN_MODS = List.of(
            // Mods that replace the client chunk storage or lifecycle
            new KnownMod("c2me", CompatibilityLevel.BLOCKING,
                    "C2ME replaces the client chunk cache and chunk lifecycle. Running Cauce alongside it is unsupported."),
            new KnownMod("bobby", CompatibilityLevel.BLOCKING,
                    "Bobby injects fake chunks into the client chunk cache. Cauce snapshots would include unloaded data."),

            // Mods that replace the chunk render pipeline
            new KnownMod("nvidium", CompatibilityLevel.BLOCKING,
                    "Nvidium replaces the chunk renderer with a GPU-driven pipeline. Cauce cannot integrate with it."),
            new KnownMod("distanthorizons", CompatibilityLevel.BLOCKING,
                    "Distant Horizons replaces the distant chunk rendering system. Cauce is incompatible with its LOD pipeline."),
            new KnownMod("voxy", CompatibilityLevel.BLOCKING,
                    "Voxy replaces the chunk rendering system with a voxel LOD engine. Cauce is incompatible with it."),

            // Mods that deeply modify the light engine (snapshots include light data)
            new KnownMod("starlight", CompatibilityLevel.BLOCKING,
                    "Starlight replaces the light engine. Cauce section snapshots may capture incompatible light state."),

            // Shader mods: usually coexist but may reduce Cauce benefits or cause visual issues
            new KnownMod("iris", CompatibilityLevel.WARNING,
                    "Iris shaders may bypass some Cauce optimisations or cause translucency issues."),
            new KnownMod("oculus", CompatibilityLevel.WARNING,
                    "Oculus shaders may bypass some Cauce optimisations or cause translucency issues."),

            // General-purpose optimisers that touch client chunks
            new KnownMod("lithium", CompatibilityLevel.WARNING,
                    "Lithium may modify chunk access patterns. Monitor for unexpected behaviour."),
            new KnownMod("ferritecore", CompatibilityLevel.WARNING,
                    "FerriteCore changes blockstate memory layout. Cauce snapshots remain safe but are less tested.")
    );

    private final List<CompatibilityIssue> detectedIssues;
    private final boolean forceOverride;

    public CauceCompatibilityManager() {
        this.forceOverride = Boolean.getBoolean("organellium.cauce.force");
        this.detectedIssues = scanLoadedMods();
    }

    /**
     * Returns {@code true} if Cauce is allowed to run on this mod combination.
     * Blocking issues disable Cauce unless the user forced it.
     */
    public boolean isCompatible() {
        if (forceOverride) {
            return true;
        }

        for (var issue : detectedIssues) {
            if (issue.level() == CompatibilityLevel.BLOCKING) {
                return false;
            }
        }

        return true;
    }

    /**
     * Returns {@code true} if the user explicitly forced Cauce on despite incompatibilities.
     */
    public boolean isForced() {
        return forceOverride;
    }

    /**
     * Returns all detected compatibility issues, both blocking and warnings.
     */
    public List<CompatibilityIssue> getDetectedIssues() {
        return Collections.unmodifiableList(detectedIssues);
    }

    /**
     * Logs the compatibility scan result at an appropriate level.
     */
    public void logIssues() {
        var logger = Organellium.logger();

        if (detectedIssues.isEmpty()) {
            logger.info("Cauce compatibility scan: no known conflicts detected.");
            return;
        }

        int blocking = 0;
        for (var issue : detectedIssues) {
            if (issue.level() == CompatibilityLevel.BLOCKING) {
                blocking++;
            }
        }

        if (forceOverride) {
            logger.warn("Cauce compatibility scan detected {} issue(s) ({} blocking), but force mode is enabled. " +
                    "Expect crashes or visual corruption.", detectedIssues.size(), blocking);
        } else if (!isCompatible()) {
            logger.warn("Cauce Chunk Renderer was automatically disabled due to {} blocking mod conflict(s). " +
                    "Add -Dorganellium.cauce.force=true to override at your own risk.", blocking);
        } else {
            logger.info("Cauce compatibility scan detected {} warning(s).", detectedIssues.size());
        }

        for (var issue : detectedIssues) {
            String prefix = "[" + issue.level().displayName() + "] " + issue.modId() + ": ";
            if (issue.level() == CompatibilityLevel.BLOCKING && !forceOverride) {
                logger.warn("{}{}", prefix, issue.message());
            } else {
                logger.info("{}{}", prefix, issue.message());
            }
        }
    }

    private static List<CompatibilityIssue> scanLoadedMods() {
        var issues = new ArrayList<CompatibilityIssue>();
        var modList = ModList.get();

        for (var known : KNOWN_MODS) {
            if (modList.isLoaded(known.modId())) {
                issues.add(new CompatibilityIssue(known.modId(), known.level(), known.message()));
            }
        }

        return issues;
    }

    public enum CompatibilityLevel {
        BLOCKING("BLOCKING"),
        WARNING("WARNING");

        private final String displayName;

        CompatibilityLevel(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }

        @Override
        public String toString() {
            return displayName.toLowerCase(Locale.ROOT);
        }
    }

    public record KnownMod(String modId, CompatibilityLevel level, String message) {
    }

    public record CompatibilityIssue(String modId, CompatibilityLevel level, String message) {
    }
}
