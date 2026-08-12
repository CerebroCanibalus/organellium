package team.visceral.organellium.impl.render.thinl;

import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;

// [DELTA] — Módulo ThinGL: capa de state-tracking GL con dirty-flags.
/**
 * Public entry point for the ThinGL state-tracking layer.
 *
 * <p>ThinGL wraps a subset of GL state changes with dirty-flag tracking to avoid redundant
 * driver calls. It is disabled by default and must be enabled with
 * {@code -Dorganellium.render.thigl=true}.</p>
 *
 * <p>When ThinGL is disabled, every helper falls back to the raw GL call so callers never need
 * to branch themselves.</p>
 */
public final class ThinGL {
    private static final ThinGL INSTANCE = new ThinGL();

    private final ThinGLMetrics metrics = new ThinGLMetrics();
    private final ThinGLStateTracker tracker = new ThinGLStateTracker(this.metrics);

    private ThinGL() {
    }

    public static ThinGL getInstance() {
        return INSTANCE;
    }

    public ThinGLStateTracker tracker() {
        return this.tracker;
    }

    public ThinGLMetrics metrics() {
        return this.metrics;
    }

    public static boolean enabled() {
        return ThinGLConfig.enabled();
    }

    public static void resetState() {
        INSTANCE.tracker.clear();
    }

    // Program
    public static void useProgram(int program) {
        if (enabled() && INSTANCE.tracker.bindProgram(program)) {
            GL20C.glUseProgram(program);
        } else if (!enabled()) {
            GL20C.glUseProgram(program);
        }
    }

    public static void unuseProgram() {
        useProgram(0);
    }

    // Texture
    public static void activeTexture(int unit) {
        if (enabled() && INSTANCE.tracker.makeTextureUnitActive(unit)) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
        } else if (!enabled()) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
        }
    }

    public static void bindTexture(int target, int handle) {
        if (enabled() && INSTANCE.tracker.makeTextureBindingActive(target, handle)) {
            GL11C.glBindTexture(target, handle);
        } else if (!enabled()) {
            GL11C.glBindTexture(target, handle);
        }
    }

    // Blend
    public static void enableBlend() {
        if (enabled() && INSTANCE.tracker.setBlend(true)) {
            GL11C.glEnable(GL11C.GL_BLEND);
        } else if (!enabled()) {
            GL11C.glEnable(GL11C.GL_BLEND);
        }
    }

    public static void disableBlend() {
        if (enabled() && INSTANCE.tracker.setBlend(false)) {
            GL11C.glDisable(GL11C.GL_BLEND);
        } else if (!enabled()) {
            GL11C.glDisable(GL11C.GL_BLEND);
        }
    }

    public static void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        if (enabled() && INSTANCE.tracker.setBlendFunc(srcRgb, dstRgb, srcAlpha, dstAlpha)) {
            GL14C.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
        } else if (!enabled()) {
            GL14C.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
        }
    }

    // Depth
    public static void enableDepthTest() {
        if (enabled() && INSTANCE.tracker.setDepthTest(true)) {
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
        } else if (!enabled()) {
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
        }
    }

    public static void disableDepthTest() {
        if (enabled() && INSTANCE.tracker.setDepthTest(false)) {
            GL11C.glDisable(GL11C.GL_DEPTH_TEST);
        } else if (!enabled()) {
            GL11C.glDisable(GL11C.GL_DEPTH_TEST);
        }
    }

    public static void depthFunc(int func) {
        if (enabled() && INSTANCE.tracker.setDepthFunc(func)) {
            GL11C.glDepthFunc(func);
        } else if (!enabled()) {
            GL11C.glDepthFunc(func);
        }
    }

    public static void depthMask(boolean mask) {
        if (enabled() && INSTANCE.tracker.setDepthMask(mask)) {
            GL11C.glDepthMask(mask);
        } else if (!enabled()) {
            GL11C.glDepthMask(mask);
        }
    }

    // Cull
    public static void enableCull() {
        if (enabled() && INSTANCE.tracker.setCull(true)) {
            GL11C.glEnable(GL11C.GL_CULL_FACE);
        } else if (!enabled()) {
            GL11C.glEnable(GL11C.GL_CULL_FACE);
        }
    }

    public static void disableCull() {
        if (enabled() && INSTANCE.tracker.setCull(false)) {
            GL11C.glDisable(GL11C.GL_CULL_FACE);
        } else if (!enabled()) {
            GL11C.glDisable(GL11C.GL_CULL_FACE);
        }
    }

    public static void cullFace(int mode) {
        if (enabled() && INSTANCE.tracker.setCullMode(mode)) {
            GL11C.glCullFace(mode);
        } else if (!enabled()) {
            GL11C.glCullFace(mode);
        }
    }

    // Scissor
    public static void enableScissor() {
        if (enabled() && INSTANCE.tracker.setScissor(true)) {
            GL11C.glEnable(GL11C.GL_SCISSOR_TEST);
        } else if (!enabled()) {
            GL11C.glEnable(GL11C.GL_SCISSOR_TEST);
        }
    }

    public static void disableScissor() {
        if (enabled() && INSTANCE.tracker.setScissor(false)) {
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
        } else if (!enabled()) {
            GL11C.glDisable(GL11C.GL_SCISSOR_TEST);
        }
    }

    public static void scissorBox(int x, int y, int width, int height) {
        if (enabled() && INSTANCE.tracker.setScissorBox(x, y, width, height)) {
            GL11C.glScissor(x, y, width, height);
        } else if (!enabled()) {
            GL11C.glScissor(x, y, width, height);
        }
    }

    // Viewport
    public static void viewport(int x, int y, int width, int height) {
        if (enabled() && INSTANCE.tracker.setViewport(x, y, width, height)) {
            GL11C.glViewport(x, y, width, height);
        } else if (!enabled()) {
            GL11C.glViewport(x, y, width, height);
        }
    }

    // Color mask
    public static void colorMask(boolean red, boolean green, boolean blue, boolean alpha) {
        if (enabled() && INSTANCE.tracker.setColorMask(red, green, blue, alpha)) {
            GL11C.glColorMask(red, green, blue, alpha);
        } else if (!enabled()) {
            GL11C.glColorMask(red, green, blue, alpha);
        }
    }
}
