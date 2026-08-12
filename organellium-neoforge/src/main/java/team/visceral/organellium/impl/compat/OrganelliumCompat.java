package team.visceral.organellium.impl.compat;

import net.neoforged.fml.ModList;
import team.visceral.cytoplasm.compat.CompatibilityManager;

/**
 * NeoForge bridge for the Cytoplasm compatibility manager.
 *
 * <p>Keeps the library loader-agnostic: the host mod supplies a {@link CompatibilityManager.ModLookup}
 * backed by NeoForge's {@link ModList}, and the manager stays pure/testable.</p>
 */
// [DELTA] — F7: puente NeoForge → CompatibilityManager unificado de Cytoplasm.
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

    private static CompatibilityManager createManager() {
        CompatibilityManager.ModLookup lookup = modId -> ModList.get().isLoaded(modId);
        CompatibilityManager manager = new CompatibilityManager(lookup, forceOverride);
        manager.registerModule(CompatModules.cauce());
        manager.registerModule(CompatModules.indirectDraw());
        manager.registerModule(CompatModules.engine());
        manager.scan();
        return manager;
    }
}
