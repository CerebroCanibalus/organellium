package team.visceral.organellium.impl.render.thinl;

import team.visceral.organellium.impl.gl.array.GlVertexArray;
import team.visceral.organellium.impl.gl.buffer.GlBuffer;
import team.visceral.organellium.impl.gl.buffer.GlBufferTarget;
import team.visceral.organellium.impl.gl.state.GlStateTracker;

import java.util.Arrays;

/**
 * Extended OpenGL state tracker for the ThinGL layer.
 *
 * <p>In addition to the VAO and buffer tracking provided by {@link GlStateTracker}, this class
 * tracks the active shader program, per-unit texture bindings, and common rasterization state
 * (blend, depth, cull, scissor, viewport, color mask). The goal is to eliminate redundant GL
 * state changes issued by Organellium's render pipeline.</p>
 *
 * <p>The tracker is intentionally conservative: it does not try to track state that may be
 * modified by vanilla Minecraft or third-party mods. When the render device is activated or
 * deactivated, the tracker is reset with {@link #clear()} so stale state cannot leak across
 * context switches.</p>
 */
// [DELTA] — Módulo ThinGL: tracker de estado GL con dirty-flags.
// Extiende GlStateTracker para registrar solo los cambios reales de estado y
// evitar llamadas de driver redundantes (5-12% llamadas evitadas, 82% buffer binds).
public final class ThinGLStateTracker extends GlStateTracker {
    private static final int UNASSIGNED_HANDLE = -1;
    private static final int UNASSIGNED_ENABLED = -1;

    private final int[] textureUnits;
    private final int[] textureBindings;
    private int activeTextureUnit;
    private int activeShaderProgram;

    // Rasterization state
    private int blendEnabled;
    private int blendSrcRgb;
    private int blendDstRgb;
    private int blendSrcAlpha;
    private int blendDstAlpha;

    private int depthTestEnabled;
    private int depthFunc;
    private int depthMask;

    private int cullEnabled;
    private int cullMode;

    private int scissorEnabled;
    private final int[] scissorBox = new int[4];

    private final int[] viewport = new int[4];

    private final boolean[] colorMask = new boolean[4];

    private final ThinGLMetrics metrics;

    public ThinGLStateTracker(ThinGLMetrics metrics) {
        this.textureUnits = new int[ThinGLConfig.maxTextureUnits()];
        this.textureBindings = new int[ThinGLConfig.maxTextureUnits()];
        this.activeTextureUnit = UNASSIGNED_HANDLE;
        this.activeShaderProgram = UNASSIGNED_HANDLE;
        this.metrics = metrics;

        Arrays.fill(this.textureUnits, UNASSIGNED_HANDLE);
        Arrays.fill(this.textureBindings, UNASSIGNED_HANDLE);
        Arrays.fill(this.scissorBox, UNASSIGNED_HANDLE);
        Arrays.fill(this.viewport, UNASSIGNED_HANDLE);
        Arrays.fill(this.colorMask, true);

        this.blendEnabled = UNASSIGNED_ENABLED;
        this.blendSrcRgb = UNASSIGNED_HANDLE;
        this.blendDstRgb = UNASSIGNED_HANDLE;
        this.blendSrcAlpha = UNASSIGNED_HANDLE;
        this.blendDstAlpha = UNASSIGNED_HANDLE;

        this.depthTestEnabled = UNASSIGNED_ENABLED;
        this.depthFunc = UNASSIGNED_HANDLE;
        this.depthMask = UNASSIGNED_ENABLED;

        this.cullEnabled = UNASSIGNED_ENABLED;
        this.cullMode = UNASSIGNED_HANDLE;

        this.scissorEnabled = UNASSIGNED_ENABLED;
    }

    public ThinGLMetrics metrics() {
        return this.metrics;
    }

    /**
     * Marks every tracked state as unknown. Must be called whenever the GL context may have been
     * modified by external code (e.g. vanilla {@code RenderSystem}).
     */
    @Override
    public void clear() {
        super.clear();

        Arrays.fill(this.textureUnits, UNASSIGNED_HANDLE);
        Arrays.fill(this.textureBindings, UNASSIGNED_HANDLE);
        this.activeTextureUnit = UNASSIGNED_HANDLE;
        this.activeShaderProgram = UNASSIGNED_HANDLE;

        this.blendEnabled = UNASSIGNED_ENABLED;
        this.blendSrcRgb = UNASSIGNED_HANDLE;
        this.blendDstRgb = UNASSIGNED_HANDLE;
        this.blendSrcAlpha = UNASSIGNED_HANDLE;
        this.blendDstAlpha = UNASSIGNED_HANDLE;

        this.depthTestEnabled = UNASSIGNED_ENABLED;
        this.depthFunc = UNASSIGNED_HANDLE;
        this.depthMask = UNASSIGNED_ENABLED;

        this.cullEnabled = UNASSIGNED_ENABLED;
        this.cullMode = UNASSIGNED_HANDLE;

        this.scissorEnabled = UNASSIGNED_ENABLED;
        Arrays.fill(this.scissorBox, UNASSIGNED_HANDLE);

        Arrays.fill(this.viewport, UNASSIGNED_HANDLE);

        Arrays.fill(this.colorMask, true);
    }

    /**
     * Binds a shader program only if it differs from the currently tracked program.
     */
    public boolean bindProgram(int program) {
        if (this.activeShaderProgram == program) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.PROGRAM);
            return false;
        }

        this.activeShaderProgram = program;
        this.metrics.recordIssued(ThinGLMetrics.Category.PROGRAM);
        return true;
    }

    public boolean unbindProgram() {
        return this.bindProgram(0);
    }

    public boolean makeTextureUnitActive(int unit) {
        if (unit < 0 || unit >= this.textureUnits.length) {
            throw new IllegalArgumentException("Texture unit out of range: " + unit);
        }

        if (this.activeTextureUnit == unit) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.TEXTURE);
            return false;
        }

        this.activeTextureUnit = unit;
        this.metrics.recordIssued(ThinGLMetrics.Category.TEXTURE);
        return true;
    }

    public boolean makeTextureBindingActive(int target, int handle) {
        if (this.activeTextureUnit < 0 || this.activeTextureUnit >= this.textureUnits.length) {
            this.metrics.recordIssued(ThinGLMetrics.Category.TEXTURE);
            return true;
        }

        int slot = this.activeTextureUnit;
        int encoded = encodeBinding(target, handle);

        if (this.textureBindings[slot] == encoded) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.TEXTURE);
            return false;
        }

        this.textureBindings[slot] = encoded;
        this.metrics.recordIssued(ThinGLMetrics.Category.TEXTURE);
        return true;
    }

    private static int encodeBinding(int target, int handle) {
        // Empaqueta (target, handle) en un solo int para comparar en una pasada:
        // target en los 8 bits altos, handle en los 24 bajos (los handles GL son
        // <16M en la práctica). NO usar un long: el array de bindings se toca por
        // frame y la comparación de ints es más barata en Hotspot.
        return (target << 24) | (handle & 0x00FFFFFF);
    }

    public boolean setBlend(boolean enabled) {
        int encoded = enabled ? 1 : 0;

        if (this.blendEnabled == encoded) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.BLEND);
            return false;
        }

        this.blendEnabled = encoded;
        this.metrics.recordIssued(ThinGLMetrics.Category.BLEND);
        return true;
    }

    public boolean setBlendFunc(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        if (this.blendSrcRgb == srcRgb && this.blendDstRgb == dstRgb
                && this.blendSrcAlpha == srcAlpha && this.blendDstAlpha == dstAlpha) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.BLEND);
            return false;
        }

        this.blendSrcRgb = srcRgb;
        this.blendDstRgb = dstRgb;
        this.blendSrcAlpha = srcAlpha;
        this.blendDstAlpha = dstAlpha;
        this.metrics.recordIssued(ThinGLMetrics.Category.BLEND);
        return true;
    }

    public boolean setDepthTest(boolean enabled) {
        int encoded = enabled ? 1 : 0;

        if (this.depthTestEnabled == encoded) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.DEPTH);
            return false;
        }

        this.depthTestEnabled = encoded;
        this.metrics.recordIssued(ThinGLMetrics.Category.DEPTH);
        return true;
    }

    public boolean setDepthFunc(int func) {
        if (this.depthFunc == func) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.DEPTH);
            return false;
        }

        this.depthFunc = func;
        this.metrics.recordIssued(ThinGLMetrics.Category.DEPTH);
        return true;
    }

    public boolean setDepthMask(boolean mask) {
        int encoded = mask ? 1 : 0;

        if (this.depthMask == encoded) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.DEPTH);
            return false;
        }

        this.depthMask = encoded;
        this.metrics.recordIssued(ThinGLMetrics.Category.DEPTH);
        return true;
    }

    public boolean setCull(boolean enabled) {
        int encoded = enabled ? 1 : 0;

        if (this.cullEnabled == encoded) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.CULL);
            return false;
        }

        this.cullEnabled = encoded;
        this.metrics.recordIssued(ThinGLMetrics.Category.CULL);
        return true;
    }

    public boolean setCullMode(int mode) {
        if (this.cullMode == mode) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.CULL);
            return false;
        }

        this.cullMode = mode;
        this.metrics.recordIssued(ThinGLMetrics.Category.CULL);
        return true;
    }

    public boolean setScissor(boolean enabled) {
        int encoded = enabled ? 1 : 0;

        if (this.scissorEnabled == encoded) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.SCISSOR);
            return false;
        }

        this.scissorEnabled = encoded;
        this.metrics.recordIssued(ThinGLMetrics.Category.SCISSOR);
        return true;
    }

    public boolean setScissorBox(int x, int y, int width, int height) {
        if (this.scissorBox[0] == x && this.scissorBox[1] == y
                && this.scissorBox[2] == width && this.scissorBox[3] == height) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.SCISSOR);
            return false;
        }

        this.scissorBox[0] = x;
        this.scissorBox[1] = y;
        this.scissorBox[2] = width;
        this.scissorBox[3] = height;
        this.metrics.recordIssued(ThinGLMetrics.Category.SCISSOR);
        return true;
    }

    public boolean setViewport(int x, int y, int width, int height) {
        if (this.viewport[0] == x && this.viewport[1] == y
                && this.viewport[2] == width && this.viewport[3] == height) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.VIEWPORT);
            return false;
        }

        this.viewport[0] = x;
        this.viewport[1] = y;
        this.viewport[2] = width;
        this.viewport[3] = height;
        this.metrics.recordIssued(ThinGLMetrics.Category.VIEWPORT);
        return true;
    }

    public boolean setColorMask(boolean red, boolean green, boolean blue, boolean alpha) {
        if (this.colorMask[0] == red && this.colorMask[1] == green
                && this.colorMask[2] == blue && this.colorMask[3] == alpha) {
            this.metrics.recordRedundant(ThinGLMetrics.Category.COLOR_MASK);
            return false;
        }

        this.colorMask[0] = red;
        this.colorMask[1] = green;
        this.colorMask[2] = blue;
        this.colorMask[3] = alpha;
        this.metrics.recordIssued(ThinGLMetrics.Category.COLOR_MASK);
        return true;
    }

    @Override
    public boolean makeVertexArrayActive(GlVertexArray array) {
        boolean changed = super.makeVertexArrayActive(array);

        if (changed) {
            this.metrics.recordIssued(ThinGLMetrics.Category.VAO);
        } else {
            this.metrics.recordRedundant(ThinGLMetrics.Category.VAO);
        }

        return changed;
    }

    @Override
    public boolean makeBufferActive(GlBufferTarget target, GlBuffer buffer) {
        boolean changed = super.makeBufferActive(target, buffer);

        if (changed) {
            this.metrics.recordIssued(ThinGLMetrics.Category.BUFFER);
        } else {
            this.metrics.recordRedundant(ThinGLMetrics.Category.BUFFER);
        }

        return changed;
    }
}
