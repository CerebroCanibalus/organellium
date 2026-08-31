// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.compat;

import net.neoforged.fml.ModList;
import team.visceral.cytoplasm.compat.CompatibilityManager;

import java.util.Set;

/**
 * NeoForge bridge for the Cytoplasm compatibility manager.
 *
 * <p>Keeps the library loader-agnostic: the host mod supplies a {@link CompatibilityManager.ModLookup}
 * backed by NeoForge's {@link ModList}, and the manager stays pure/testable.</p>
 */
public final class OrganelliumCompat {
    private static volatile CompatibilityManager INSTANCE;
    private static volatile boolean forceOverride = Boolean.getBoolean("organellium.compat.force");

    private OrganelliumCompat() {
    }

    /**
     * Lazily builds (once) the unified manager with all registered modules.
     * Safe to call from any thread.
     */
    public static CompatibilityManager manager() {
        CompatibilityManager local = INSTANCE;
        if (local == null) {
            synchronized (OrganelliumCompat.class) {
                local = INSTANCE;
                if (local == null) {
                    local = createManager();
                    INSTANCE = local;
                }
            }
        }
        return local;
    }

    /** Force flag used by {@code /organellium compat force} (testing only). */
    public static void setForceOverride(boolean force) {
        forceOverride = force;
        INSTANCE = null; // rebuild on next access
    }

    public static boolean isForceOverride() {
        return forceOverride;
    }

    // ----------------------------------------------------------------------
    // FASE 2.5 — sub-part shortcuts for engine integration. Multiplayer-first:
    // callers (organellium-engine mixins) check these BEFORE engaging the
    // corresponding FASE 2.x feature to avoid runtime conflicts with other mods.
    // ----------------------------------------------------------------------

    /** True when the engine's threading sub-part should be disabled (e.g. Lithium loaded). */
    public static boolean isThreadingSubPartBlocked() {
        return manager().isSubPartBlocked("engine", "worldgen.threading");
    }

    /** True when the engine's light sub-part should be disabled (e.g. Starlight loaded). */
    public static boolean isLightSubPartBlocked() {
        return manager().isSubPartBlocked("engine", "worldgen.light");
    }

    /** All blocked sub-parts for the engine module (immutable set). */
    public static Set<String> blockedEngineSubParts() {
        return manager().allBlockedSubParts("engine");
    }

    /** Shortcut for the C2ME whole-engine block (no sub-part, must fully disable). */
    public static boolean isEngineModuleBlocked() {
        return !manager().isModuleCompatible("engine");
    }

    private static CompatibilityManager createManager() {
        CompatibilityManager.ModLookup lookup = modId -> ModList.get().isLoaded(modId);
        CompatibilityManager manager = new CompatibilityManager(lookup, forceOverride);
        manager.registerModule(CompatModules.cauce());
        manager.registerModule(CompatModules.indirectDraw());
        // FASE 2.5: register the extended engine module (multiple modules, each
        // tagged with a SPECIFIC affectedSubPart). The legacy engine() module is
        // kept available for callers that still expect a single-module signature.
        for (var engineMod : CompatModules.engineFase25()) {
            manager.registerModule(engineMod);
        }
        manager.scan();
        return manager;
    }
}
