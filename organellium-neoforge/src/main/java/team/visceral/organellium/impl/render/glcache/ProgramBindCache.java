package team.visceral.organellium.impl.render.glcache;

import team.visceral.organellium.impl.render.ShaderModBridge;

/**
 * Suppresses redundant {@code glUseProgram} driver calls.
 *
 * <p>Vanilla's {@code GlStateManager._glUseProgram} does NOT cache the current program
 * (verified against decompiled 1.21.1: it calls {@code GL20.glUseProgram} unconditionally),
 * yet frames contain hundreds of consecutive binds of the SAME program (particles of one
 * type, HUD text runs, chunk passes). Each redundant call costs driver validation time.</p>
 *
 * <p>This replaces the archived ThinGL module (2026-08-24): a full state tracker was
 * redundant with vanilla's own caching (blend/depth/cull/texture binds are already cached
 * by GlStateManager). The ONLY genuinely uncached state worth suppressing is the program
 * bind — so this is a surgical single-purpose cache instead of a second tracker.</p>
 *
 * <p>Safety design:</p>
 * <ul>
 *   <li><b>Shader mods bypass us</b>: Iris/Oculus and Nvidium call raw GL or replace the
 *       pipeline entirely — the cache self-disables via {@link ShaderModBridge}.</li>
 *   <li><b>Per-frame resync</b>: the first bind of every frame always executes, bounding
 *       any desync caused by third-party code calling raw {@code glUseProgram} within a
 *       single frame.</li>
 *   <li><b>Context switches</b>: invalidated on device activate/deactivate.</li>
 *   <li><b>Kill switch</b>: {@code -Dorganellium.render.programcache=false}.</li>
 * </ul>
 */
// [DELTA] — Módulo ProgramBindCache: sucesor quirúrgico de ThinGL (archivado 2026-08-24).
// Cachear _glUseProgram era lo ÚNICO con valor real del tracker viejo: vanilla ya cachea
// blend/depth/cull/textures. Un solo int + flag de frame, sin tracker paralelo.
public final class ProgramBindCache {
    private static final boolean ENABLED_BY_PROPERTY = Boolean.parseBoolean(
            System.getProperty("organellium.render.programcache", "true"));

    private static int lastProgram = -1;
    private static boolean firstBindOfFrame = true;

    private ProgramBindCache() {
    }

    public static boolean enabled() {
        // Shader mods rebind programs through their own pipelines (raw GL) — stay out of the way.
        return ENABLED_BY_PROPERTY && !ShaderModBridge.areShadersEnabled() && !ShaderModBridge.isNvidiumEnabled();
    }

    /**
     * Called from the {@code _glUseProgram} mixin HEAD.
     *
     * @return {@code true} if the native call can be skipped (same program, same frame).
     */
    public static boolean trySkip(int program) {
        if (!ENABLED_BY_PROPERTY || ShaderModBridge.isNvidiumEnabled()) {
            lastProgram = program;
            return false;
        }

        if (!firstBindOfFrame && program == lastProgram) {
            return true;
        }

        lastProgram = program;
        firstBindOfFrame = false;
        return false;
    }

    /** Frame boundary: forces the next bind to execute, healing any external desync. */
    public static void markFrameStart() {
        firstBindOfFrame = true;
    }

    /** Full invalidation (device context switch). */
    public static void invalidate() {
        lastProgram = -1;
        firstBindOfFrame = true;
    }
}
