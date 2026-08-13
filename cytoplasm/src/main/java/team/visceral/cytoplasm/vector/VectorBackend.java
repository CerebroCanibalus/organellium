package team.visceral.cytoplasm.vector;

import java.util.Locale;

/**
 * Detects SIMD capabilities at runtime (F8.1).
 *
 * <p>The engine's Density Function Compiler (DFC) generates evaluation code in
 * two shapes depending on what the JVM exposes:</p>
 * <ul>
 *   <li><b>Branchless scalar loops</b> — always available; HotSpot C2
 *       auto-vectorizes them (Superword) into AVX2/AVX-512. This is the default
 *       and the fallback: works on any JVM 21 with zero flags.</li>
 *   <li><b>Explicit Vector API</b> ({@code jdk.incubator.vector}) — only when the
 *       launcher passed {@code --add-modules=jdk.incubator.vector} (flags.sh and
 *       several Minecraft launchers already generate it). The DFC emits
 *       {@code Float64Vector} code only when {@link #isVectorApiAvailable()}.
 *       Never a hard requirement.</li>
 * </ul>
 *
 * <p>Detection is by reflection so this library compiles and runs on any JVM
 * without incubator modules present.</p>
 */
// [DELTA] — Cytoplasm: detección de SIMD (Vector API) con fallback a auto-vectorización.
public final class VectorBackend {

    /** The incubating Vector API module/class, if present. */
    private static final String VECTOR_CLASS = "jdk.incubator.vector.Float64Vector";
    private static final boolean VECTOR_API_AVAILABLE = detectVectorApi();

    private VectorBackend() {
    }

    private static boolean detectVectorApi() {
        try {
            Class.forName(VECTOR_CLASS);
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /** True if {@code jdk.incubator.vector} is loadable (launcher passed --add-modules). */
    public static boolean isVectorApiAvailable() {
        return VECTOR_API_AVAILABLE;
    }

    /**
     * SIMD lane width in doubles that the current CPU can process at once
     * (128/256/512 bits → 2/4/8 doubles). Detected from system properties; falls
     * back to 4 (AVX2, the common floor on modern x64) when unknown. Used by the
     * DFC to size bulk evaluation batches.
     */
    public static int simdLanes() {
        // Explicit feature flags (some launchers set them); else best-effort arch sniff.
        String[] props = {
                "org.graalvm.vector.width", "jdk.vm.vector.width", "org.organellium.vector.lanes"
        };
        for (String prop : props) {
            String v = System.getProperty(prop);
            if (v != null) {
                try {
                    int lanes = Integer.parseInt(v.trim());
                    if (lanes > 0) {
                        return lanes;
                    }
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
        }
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (arch.contains("aarch64") || arch.contains("arm")) {
            return 2; // NEON: 128-bit = 2 doubles
        }
        return 4; // x86-64: AVX2 = 256-bit = 4 doubles (AVX-512 would be 8)
    }

    /** Human-readable backend report (for /organellium engine status). */
    public static String report() {
        return "vectorApi=" + VECTOR_API_AVAILABLE + " | simdLanes=" + simdLanes();
    }
}
