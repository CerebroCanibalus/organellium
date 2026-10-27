// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.compat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Unified compatibility manager for Organellium's modules.
 *
 * <p>Consolidates the previous per-module managers ({@code CauceCompatibilityManager}
 * and {@code RenderCompatibilityManager}, which were ~99% copy-paste) into one registry
 * of {@link CompatModule}s. Each module declares the mods it knows about, the level of
 * conflict (blocking vs warning), and — for localized compatibility — the sub-parts it
 * is willing to disable instead of shutting down the whole module.</p>
 *
 * <p><b>Localized compatibility:</b> a module may declare that a conflicting mod only
 * interacts with a specific sub-part (e.g. "worldgen.structures" instead of the whole
 * worldgen engine). The manager reports these conflicts so callers can disable only the
 * affected sub-part. See {@link CompatModule#affectedSubPart()}.</p>
 *
 * <p>Pure logic: mod presence is resolved by a {@link ModLookup} supplied by the
 * host platform (NeoForge), keeping this library loader-agnostic and unit-testable.</p>
 */
public class CompatibilityManager {

    /** How a platform reports whether a mod is loaded. Implemented by NeoForge in the host mod. */
    @FunctionalInterface
    public interface ModLookup {
        boolean isLoaded(String modId);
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

    /** A known conflicting mod and how severe the conflict is. */
    public record KnownMod(String modId, CompatibilityLevel level, String message) {
    }

    /** A resolved conflict for a loaded mod. */
    public record CompatibilityIssue(String moduleId, String modId, CompatibilityLevel level, String message, String subPart) {
    }

    /**
     * A module of Organellium that can be auto-disabled or restricted when conflicts are found.
     */
    public static final class CompatModule {
        private final String id;
        private final List<KnownMod> knownMods;
        private final String affectedSubPart;

        public CompatModule(String id, List<KnownMod> knownMods) {
            this(id, knownMods, null);
        }

        /**
         * @param affectedSubPart if non-null, a conflict only disables this sub-part of the
         *                        module (localized compatibility) instead of the whole module.
         *                        Example: {@code "worldgen.structures"}.
         */
        public CompatModule(String id, List<KnownMod> knownMods, String affectedSubPart) {
            this.id = id;
            this.knownMods = List.copyOf(knownMods);
            this.affectedSubPart = affectedSubPart;
        }

        public String id() {
            return id;
        }

        public List<KnownMod> knownMods() {
            return knownMods;
        }

        /** Non-null when this module supports localized (sub-part) disabling. */
        public String affectedSubPart() {
            return affectedSubPart;
        }
    }

    private final List<CompatModule> modules = new ArrayList<>();
    private final ModLookup modLookup;
    private final boolean forceOverride;

    private List<CompatibilityIssue> cachedIssues;

    /**
     * @param modLookup      platform callback for "is mod X loaded"
     * @param forceOverride  user forced all modules on despite conflicts (system property)
     */
    public CompatibilityManager(ModLookup modLookup, boolean forceOverride) {
        this.modLookup = modLookup;
        this.forceOverride = forceOverride;
    }

    /** Registers a module. Call before {@link #scan()}. */
    public void registerModule(CompatModule module) {
        this.modules.add(module);
        this.cachedIssues = null;
    }

    /** Returns all registered modules. */
    public List<CompatModule> modules() {
        return Collections.unmodifiableList(modules);
    }

    /**
     * Scans loaded mods against all registered modules. Cached until modules change.
     */
    public synchronized List<CompatibilityIssue> scan() {
        if (cachedIssues != null) {
            return cachedIssues;
        }
        var issues = new ArrayList<CompatibilityIssue>();
        for (var module : modules) {
            for (var known : module.knownMods()) {
                if (modLookup.isLoaded(known.modId())) {
                    issues.add(new CompatibilityIssue(
                            module.id(), known.modId(), known.level(), known.message(), module.affectedSubPart()));
                }
            }
        }
        this.cachedIssues = Collections.unmodifiableList(issues);
        return cachedIssues;
    }

    /**
     * Returns {@code true} if the given module can run (no blocking issue for it).
     * If the module has an {@code affectedSubPart}, blocking issues only restrict that
     * sub-part — the module itself is still allowed.
     */
    public boolean isModuleCompatible(String moduleId) {
        if (forceOverride) {
            return true;
        }
        for (var issue : scan()) {
            if (issue.moduleId().equals(moduleId)
                    && issue.level() == CompatibilityLevel.BLOCKING
                    && issue.subPart() == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the sub-part of a module that must be disabled due to a blocking conflict,
     * or {@code null} when the whole module is fine. This is the localized-compatibility API:
     * callers disable only this sub-part instead of the entire module.
     */
    public String blockedSubPart(String moduleId) {
        if (forceOverride) {
            return null;
        }
        for (var issue : scan()) {
            if (issue.moduleId().equals(moduleId)
                    && issue.level() == CompatibilityLevel.BLOCKING
                    && issue.subPart() != null) {
                return issue.subPart();
            }
        }
        return null;
    }

    /**
     * FASE 2.5 — returns {@code true} when a specific sub-part of a module is blocked
     * by a {@code BLOCKING}-level conflict. Distinct from {@link #blockedSubPart}
     * which only returns the FIRST blocked sub-part: this method lets a caller check
     * each sub-part independently (e.g. {@code "worldgen.threading"} disabled but
     * {@code "worldgen.light"} enabled).
     *
     * <p>Multiplayer-first use case: when Lithium is loaded, the engine module's
     * {@code "worldgen.threading"} sub-part is blocked (Lithium modifies chunk access
     * patterns in ways that conflict with our Cytoplasm parallelization). The caller
     * can then disable threading-specific features while keeping other sub-parts
     * (light engine, structure generation) enabled.
     *
     * <p>{@code forceOverride=true} short-circuits to {@code false} — force mode
     * overrides the block.
     */
    public boolean isSubPartBlocked(String moduleId, String subPart) {
        if (forceOverride) {
            return false;
        }
        if (subPart == null) {
            return false;
        }
        for (var issue : scan()) {
            if (issue.moduleId().equals(moduleId)
                    && issue.level() == CompatibilityLevel.BLOCKING
                    && subPart.equals(issue.subPart())) {
                return true;
            }
        }
        return false;
    }

    /**
     * FASE 2.5 — convenience: returns the set of all blocked sub-parts for a module.
     * Used by callers that need to disable each sub-part independently. Returns an
     * immutable set; empty set when no sub-parts are blocked.
     */
    public java.util.Set<String> allBlockedSubParts(String moduleId) {
        if (forceOverride) {
            return java.util.Set.of();
        }
        java.util.Set<String> blocked = new java.util.HashSet<>();
        for (var issue : scan()) {
            if (issue.moduleId().equals(moduleId)
                    && issue.level() == CompatibilityLevel.BLOCKING
                    && issue.subPart() != null) {
                blocked.add(issue.subPart());
            }
        }
        return java.util.Collections.unmodifiableSet(blocked);
    }

    public boolean isForced() {
        return forceOverride;
    }

    public int blockingCount() {
        int count = 0;
        for (var issue : scan()) {
            if (issue.level() == CompatibilityLevel.BLOCKING) {
                count++;
            }
        }
        return count;
    }

    /**
     * Renders the report shown by {@code /organellium compat}.
     */
    public String report() {
        var issues = scan();
        if (issues.isEmpty()) {
            return "Compatibility scan: no known conflicts detected. All Organellium modules can run.";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "Compatibility scan: %d issue(s), %d blocking. Force mode: %s",
                issues.size(), blockingCount(), forceOverride ? "ON (risk accepted)" : "off"));
        for (var issue : issues) {
            sb.append(String.format(Locale.ROOT, "\n  [%s] %s (module '%s')",
                    issue.level().displayName(), issue.modId(), issue.moduleId()));
            if (issue.subPart() != null) {
                sb.append(String.format(Locale.ROOT, " affects sub-part '%s'", issue.subPart()));
            }
            sb.append(": ").append(issue.message());
        }
        return sb.toString();
    }
}
