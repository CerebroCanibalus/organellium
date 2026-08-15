package team.visceral.organellium.engine.parity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Registry of dimension parity profiles (F8.3b).
 *
 * <p>Pure engine data (no Minecraft), global singleton like the NeoForge-side
 * {@code CompatModules}: mods and the bridge register dimensions to be parity-
 * checked and can include/exclude them at runtime. The default profile set is
 * the three vanilla dimensions; adding a modded dimension is one line:
 * {@code ParityRegistry.register(new ParityProfile("modid:dim", seed, 0, 0, 4))}
 * and excluding a problem dimension is {@code ParityRegistry.exclude("modid:dim")}.</p>
 *
 * <p>Thread-safety: the registry is read during worldgen setup (server thread)
 * and written by mod constructors/event handlers (before world load). Writes are
 * guarded; reads are safe after the class is fully constructed. This mirrors the
 * {@code CompatibilityManager} pattern (Cytoplasm) — synchronous, no concurrent
 * mutation expected.</p>
 */
// [DELTA] — F8.3b: registro de perfiles de paridad por dimensión.
public final class ParityRegistry {

    /** Vanilla defaults: the three dimensions every install has. */
    private static final List<ParityProfile> DEFAULT_PROFILES = List.of(
            new ParityProfile("minecraft:overworld", 1024L, 0, 0, 4),
            new ParityProfile("minecraft:the_nether", 1024L, 0, 0, 4),
            new ParityProfile("minecraft:the_end", 1024L, 0, 0, 4)
    );

    /** NOTE: declared AFTER DEFAULT_PROFILES — Java static initializers run in
     *  declaration order, and the constructor reads DEFAULT_PROFILES. */
    private static final ParityRegistry INSTANCE = new ParityRegistry();

    private final Map<String, ParityProfile> profiles = new LinkedHashMap<>();
    private final Set<String> excluded = new LinkedHashSet<>();

    private ParityRegistry() {
        for (ParityProfile profile : DEFAULT_PROFILES) {
            profiles.put(profile.dimensionKey(), profile);
        }
    }

    /**
     * Package-private constructor for fresh instances in tests (same package).
     * Production code uses the singleton via {@link #getInstance()}.
     */
    ParityRegistry(boolean loadDefaults) {
        if (loadDefaults) {
            for (ParityProfile profile : DEFAULT_PROFILES) {
                profiles.put(profile.dimensionKey(), profile);
            }
        }
    }

    public static ParityRegistry getInstance() {
        return INSTANCE;
    }

    /** Registers (or replaces) a parity profile for a dimension. */
    public synchronized void register(ParityProfile profile) {
        Objects.requireNonNull(profile, "profile");
        profiles.put(profile.dimensionKey(), profile);
        excluded.remove(profile.dimensionKey());
    }

    /** Marks a dimension as excluded from parity checks (e.g. a modded dim that
     *  legitimately diverges from vanilla worldgen). */
    public synchronized void exclude(String dimensionKey) {
        Objects.requireNonNull(dimensionKey, "dimensionKey");
        excluded.add(dimensionKey);
    }

    /** Re-includes a previously excluded dimension. */
    public synchronized void include(String dimensionKey) {
        excluded.remove(dimensionKey);
    }

    /** True if the dimension has a profile AND is not excluded. */
    public synchronized boolean shouldCheck(String dimensionKey) {
        return profiles.containsKey(dimensionKey) && !excluded.contains(dimensionKey);
    }

    /** Returns the profile for a dimension, or null if none registered. */
    public synchronized ParityProfile get(String dimensionKey) {
        return profiles.get(dimensionKey);
    }

    /** All registered profiles (including excluded ones — excludes are a filter). */
    public synchronized List<ParityProfile> profiles() {
        return new ArrayList<>(profiles.values());
    }

    /** Registered dimensions that pass the include/exclude filter. */
    public synchronized List<ParityProfile> activeProfiles() {
        List<ParityProfile> active = new ArrayList<>();
        for (Map.Entry<String, ParityProfile> e : profiles.entrySet()) {
            if (!excluded.contains(e.getKey())) {
                active.add(e.getValue());
            }
        }
        return active;
    }

    /** Excluded dimension keys (read-only view). */
    public synchronized Set<String> excludedKeys() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(excluded));
    }

    /** Parses a {@code -Dorganellium.engine.parity.dimensions} CSV value:
     *  {@code +modid:dim1,-modid:dim2} adds/removes profiles and excludes.
     *  Unknown keys are registered as defaults (auto-detection happens later
     *  in the bridge, which can drop unsupported generators). */
    public synchronized void applyConfigCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return;
        }
        for (String raw : csv.split(",")) {
            String s = raw.trim();
            if (s.isEmpty()) {
                continue;
            }
            if (s.startsWith("+")) {
                String key = s.substring(1).trim();
                if (!key.isEmpty() && !profiles.containsKey(key)) {
                    // Default profile: seed 1024, chunk 0,0, step 4. The bridge
                    // resolves settings; unsupported generators are dropped.
                    profiles.put(key, new ParityProfile(key, 1024L, 0, 0, 4));
                    excluded.remove(key);
                }
            } else if (s.startsWith("-")) {
                String key = s.substring(1).trim();
                if (!key.isEmpty()) {
                    exclude(key);
                }
            } else {
                // Bare key = ensure present (same as + without default override).
                if (!profiles.containsKey(s)) {
                    profiles.put(s, new ParityProfile(s, 1024L, 0, 0, 4));
                }
            }
        }
    }

    /** Human-readable status (for diagnostics). */
    public synchronized String report() {
        StringBuilder sb = new StringBuilder();
        sb.append("parityProfiles=");
        for (Map.Entry<String, ParityProfile> e : profiles.entrySet()) {
            sb.append(e.getKey());
            if (excluded.contains(e.getKey())) {
                sb.append("(excluded)");
            }
            sb.append(',');
        }
        if (sb.charAt(sb.length() - 1) == ',') {
            sb.setLength(sb.length() - 1);
        }
        return sb.toString();
    }
}
