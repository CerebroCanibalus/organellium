package team.visceral.organellium.impl.render.profiling;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.common.NeoForge;
import team.visceral.organellium.impl.util.TextureUtil;

/**
 * Small on-screen overlay that shows lighting diagnostics when lightmap debug is active.
 *
 * <p>Triggered by {@code /organellium profile lightdebug on}. Updates every ~10 seconds
 * (every 200 ticks). Does NOT require F3 — the overlay draws independently of the debug
 * screen.</p>
 */
// [DELTA] — Módulo Profiling: overlay de depuración de luz en pantalla.
// Visualiza datos de iluminación por chunk/quad para diagnosticar regresiones
// de luz (B1) directamente en juego.
public final class LightDebugOverlay {
    private static final int UPDATE_INTERVAL_TICKS = 200; // ~10 s

    private final Minecraft mc;
    private final RenderPipelineProfiler profiler;

    private String cachedLine1 = "";
    private String cachedLine2 = "";
    private int ticksSinceUpdate = 0;

    public LightDebugOverlay() {
        this.mc = Minecraft.getInstance();
        this.profiler = RenderPipelineProfiler.getInstance();

        NeoForge.EVENT_BUS.addListener(this::onRenderGuiPost);
    }

    private void onRenderGuiPost(RenderGuiEvent.Post event) {
        if (!this.profiler.isLightDebug()) {
            return; // overlay hidden when lightdebug is OFF
        }

        // Throttle data capture to every ~10 seconds
        if (this.ticksSinceUpdate >= UPDATE_INTERVAL_TICKS || this.cachedLine1.isEmpty()) {
            refreshData();
            this.ticksSinceUpdate = 0;
        }
        this.ticksSinceUpdate++;

        // Draw overlay in top-right corner
        GuiGraphics gui = event.getGuiGraphics();
        int screenWidth = this.mc.getWindow().getGuiScaledWidth();

        int x = screenWidth - 180;
        int y = 4;

        // Semi-transparent background
        gui.fill(x - 2, y - 2, screenWidth - 2, y + 22, 0x88000000);

        gui.drawString(this.mc.font, this.cachedLine1, x, y, 0xFFFF55, false);
        gui.drawString(this.mc.font, this.cachedLine2, x, y + 10, 0xFFFF55, false);
    }

    private void refreshData() {
        int lightTexId = TextureUtil.getLightTextureId();
        int blockTexId = TextureUtil.getBlockTextureId();
        this.cachedLine1 = "§e[Light] §rtex: " + lightTexId + " blk: " + blockTexId;

        ClientLevel level = this.mc.level;
        LocalPlayer player = this.mc.player;

        if (level != null && player != null) {
            BlockPos pos = player.blockPosition();
            float skyDarken = level.getSkyDarken();
            float blockRaw = level.getLightEngine().getRawBrightness(pos, 0);
            long time = level.getDayTime() % 24000;
            this.cachedLine2 = String.format("§e[Light] §r%d %d %d | skyD=%d blk=%d time=%d",
                    pos.getX(), pos.getY(), pos.getZ(),
                    (int) (skyDarken * 100), (int) blockRaw, time);
        } else {
            this.cachedLine2 = "§e[Light] §r(world not ready)";
        }
    }
}
