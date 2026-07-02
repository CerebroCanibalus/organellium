package team.visceral.organellium.impl.render.indirect;

import net.neoforged.fml.ModList;
import team.visceral.organellium.impl.Organellium;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Detects mods known to conflict with the experimental indirect-draw renderer.
 *
 * <p>Indirect draw is more invasive than the default terrain renderer, so the compatibility check is
 * conservative. Blocking mods cause an automatic fallback to the legacy multi-draw path. The user can
 * override this with {@code -Dorganellium.render.indirect_draw.force=true}.</p>
 */
public final class RenderCompatibilityManager {
    private static final boolean FORCE = Boolean.getBoolean("organellium.render.indirect_draw.force");

    private static final List<KnownMod> KNOWN_MODS = List.of(
            // Mods that replace the chunk render pipeline entirely
            new KnownMod("nvidium", CompatibilityLevel.BLOCKING,
                    "Nvidium replaces the chunk renderer with a GPU-driven pipeline. Indirect draw cannot integrate with it."),
            new KnownMod("distanthorizons", CompatibilityLevel.BLOCKING,
                    "Distant Horizons replaces distant chunk rendering. Indirect draw is incompatible with its LOD pipeline."),
            new KnownMod("voxy", CompatibilityLevel.BLOCKING,
                    "Voxy replaces the chunk rendering system with a voxel LOD engine. Indirect draw is incompatible with it."),

            // Shader mods: usually coexist but may bypass or conflict with our SSBO/state
            new KnownMod("iris", CompatibilityLevel.WARNING,
                    "Iris shaders may bypass Organellium's terrain pipeline. Monitor for visual issues."),
            new KnownMod("oculus", CompatibilityLevel.WARNING,
                    "Oculus shaders may bypass Organellium's terrain pipeline. Monitor for visual issues.")
    );

    private final List<CompatibilityIssue> detectedIssues;

    public RenderCompatibilityManager() {
        this.detectedIssues = scanLoadedMods();
    }

    public boolean isCompatible() {
        if (FORCE) {
            return true;
        }

        for (var issue : detectedIssues) {
            if (issue.level() == CompatibilityLevel.BLOCKING) {
                return false;
            }
        }

        return true;
    }

    public boolean isForced() {
        return FORCE;
    }

    public List<CompatibilityIssue> getDetectedIssues() {
        return Collections.unmodifiableList(detectedIssues);
    }

    public void logIssues() {
        var logger = Organellium.logger();

        if (detectedIssues.isEmpty()) {
            logger.info("Indirect draw compatibility scan: no known conflicts detected.");
            return;
        }

        int blocking = 0;
        for (var issue : detectedIssues) {
            if (issue.level() == CompatibilityLevel.BLOCKING) {
                blocking++;
            }
        }

        if (FORCE) {
            logger.warn("Indirect draw compatibility scan detected {} issue(s) ({} blocking), but force mode is enabled. " +
                    "Expect crashes or visual corruption.", detectedIssues.size(), blocking);
        } else if (!isCompatible()) {
            logger.warn("Indirect draw was automatically disabled due to {} blocking mod conflict(s). " +
                    "Add -Dorganellium.render.indirect_draw.force=true to override at your own risk.", blocking);
        } else {
            logger.info("Indirect draw compatibility scan detected {} warning(s).", detectedIssues.size());
        }

        for (var issue : detectedIssues) {
            String prefix = "[" + issue.level().displayName() + "] " + issue.modId() + ": ";
            if (issue.level() == CompatibilityLevel.BLOCKING && !FORCE) {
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
