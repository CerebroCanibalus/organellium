package team.visceral.organellium.impl.bridge.dfc;

/**
 * Configuration flags for the DFC.
 *
 * <p>F8.4.1 DFC — Density Function Compiler (2026-08-18).</p>
 */
// [DELTA] — F8.4.1: configuración del DFC.
public final class DfcConfig {

    /** Minimum AST node count to justify compilation. */
    public static final int MIN_NODES_TO_COMPILE = 8;

    /** Maximum AST node count (safety valve). */
    public static final int MAX_NODES_TO_COMPILE = 2000;

    /** Enable DFC (runtime toggle). */
    public static boolean enabled = true;

    /** Log compilation events. */
    public static boolean logCompilation = true;

    /** Log AST details during compilation. */
    public static boolean logAst = false;
}
