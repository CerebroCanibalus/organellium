// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.common.sodium;

import team.visceral.organellium.api.service.FlawlessFramesService;

import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Implements the "Flawless Frames" feature using which third-party mods can instruct Organellium to sacrifice
 * performance (even beyond the point where it can no longer achieve interactive frame rates) in exchange for
 * a noticeable boost to quality.
 *
 * In Organellium's case, this means waiting for all chunks to be fully updated and ready for rendering before each frame.
 *
 * The package name of this class contains ".sodium." for compatibility with mods that detect Sodium-derived renderers.
 *
 * See https://github.com/grondag/frex/pull/9
 */
public class FlawlessFrames {
    private static final Set<Object> ACTIVE = ConcurrentHashMap.newKeySet();

    @SuppressWarnings("unchecked")
    public static void onClientInitialization() {
        Function<String, Consumer<Boolean>> provider = name -> {
            Object token = new Object();
            return active -> {
                if (active) {
                    ACTIVE.add(token);
                } else {
                    ACTIVE.remove(token);
                }
            };
        };

        // Platform-independent entrypoint via ServiceLoader
        ServiceLoader.load(FlawlessFramesService.class, FlawlessFrames.class.getClassLoader()).stream()
                .map(ServiceLoader.Provider::get)
                .forEach(s -> s.acceptController(provider));
    }

    public static boolean isActive() {
        return !ACTIVE.isEmpty();
    }
}
