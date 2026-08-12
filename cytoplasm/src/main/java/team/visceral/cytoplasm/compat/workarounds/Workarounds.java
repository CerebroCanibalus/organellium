package team.visceral.cytoplasm.compat.workarounds;

import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Core workaround registry: decides which hardware/driver workarounds are necessary
 * and exposes {@link #isWorkaroundEnabled(Reference)} to the rest of the host.
 *
 * <p>Pure logic: the decision of <em>which</em> workarounds apply is delegated to
 * {@link WorkaroundDetector}s supplied by the host platform (NeoForge), keeping the
 * library free of Minecraft/LWJGL/oshi dependencies. This is the shared core that
 * previously lived inside the host mod's {@code Workarounds} class.</p>
 */
// [DELTA] — Cytoplasm: núcleo de workarounds de hardware/driver (F7).
public class Workarounds {
    private static final AtomicReference<Set<Reference>> ACTIVE_WORKAROUNDS =
            new AtomicReference<>(EnumSet.noneOf(Reference.class));

    private Workarounds() {
    }

    /**
     * Runs the given detectors and records which workarounds are necessary.
     * Safe to call multiple times; the last {@code init} wins.
     */
    public static void init(WorkaroundDetector... detectors) {
        var workarounds = EnumSet.noneOf(Reference.class);
        for (WorkaroundDetector detector : detectors) {
            workarounds.addAll(detector.detectNecessaryWorkarounds());
        }
        ACTIVE_WORKAROUNDS.set(EnumSet.copyOf(workarounds));
    }

    public static boolean isWorkaroundEnabled(Reference id) {
        return ACTIVE_WORKAROUNDS.get().contains(id);
    }

    public static Set<Reference> activeWorkarounds() {
        return Set.copyOf(ACTIVE_WORKAROUNDS.get());
    }

    /** The known workarounds. Kept in the library so hosts share the same vocabulary. */
    public enum Reference {
        /**
         * The NVIDIA driver applies "Threaded Optimizations" when Minecraft is detected,
         * causing severe performance issues and crashes.
         */
        NVIDIA_THREADED_OPTIMIZATIONS,

        /**
         * Requesting a No Error Context causes a crash at startup when using a Wayland session.
         */
        NO_ERROR_CONTEXT_UNSUPPORTED,
    }

    /** Platform hook: detect which workarounds are necessary on this machine. */
    @FunctionalInterface
    public interface WorkaroundDetector {
        Set<Reference> detectNecessaryWorkarounds();
    }
}
