// [DELTA] Organellium (2026-10-22) - Modificado sobre Volcanic (vendor net/vulkanmod): la pantalla de
// carga es NUESTRA. Fondo de cavidad, vasos que crecen con el progreso, celulas flotando y la barra
// como electrocardiograma. El arte vive en SplashVisceral; aqui solo se engancha y se pinta el sello.
package net.vulkanmod.mixin.screen;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.Util;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.gui.splash.SplashVisceral;

import java.util.function.IntSupplier;

@Mixin(LoadingOverlay.class)
public class LoadingOverlayM {

    @Shadow
    private long fadeOutStart;

    @Shadow
    private float currentProgress;

    @Shadow
    @Final
    @Mutable
    private static IntSupplier BRAND_BACKGROUND;

    /** El sello de la esquina (la estampa de 32x32, que es justo el tamano al que se dibuja). (^-^) */
    @Unique
    private static ResourceLocation organellium$splash;

    /** La escena visceral. Una instancia por overlay; guarda celulas y vasos ya generados. (o_o) */
    @Unique
    private final SplashVisceral organellium$visceral = new SplashVisceral();

    /** Reloj propio de aparicion: NO usamos `fadeInStart` (ver organellium$alpha). (u_u) */
    @Unique
    private long organellium$firstFrame = -1L;

    @Inject(method = "<clinit>", at = @At("TAIL"))
    private static void organellium$brandBackground(CallbackInfo ci) {
        // [DELTA] El naranja fuego de Volcanic muere aqui: cavidad casi negra con rojo podrido. (T_T)
        BRAND_BACKGROUND = () -> SplashVisceral.BACKGROUND;
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    public void organellium$init(CallbackInfo ci) {
        organellium$splash = ResourceLocation.fromNamespaceAndPath(
                "organellium", "textures/organellium/gui/logo_stamp.png"
        );
    }

    @Inject(method = "render", at = @At("TAIL"))
    public void organellium$render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick,
                                   CallbackInfo ci) {
        long now = Util.getMillis();
        if (organellium$firstFrame < 0L) {
            organellium$firstFrame = now;
        }

        float alpha = organellium$alpha(now);
        int w = guiGraphics.guiWidth();
        int h = guiGraphics.guiHeight();

        RenderSystem.enableBlend();
        organellium$visceral.render(guiGraphics, w, h, currentProgress, alpha, now);

        // La barra va DESPUES de la escena: el vineteado de la membrana la apagaria si fuera antes. (o_O)
        if (SplashVisceral.ENABLED) {
            organellium$visceral.renderBar(guiGraphics, organellium$barMinX(w, h), organellium$barY(h) - 5,
                    organellium$barMaxX(w, h), organellium$barY(h) + 5, currentProgress, alpha, now);
        }

        int texW = 32;
        int texH = 32;
        int margin = 10;
        int x = w - texW - margin;
        int y = h - texH - margin;

        guiGraphics.setColor(1.0f, 1.0f, 1.0f, 0.5f * alpha);
        guiGraphics.blit(organellium$splash, x, y, 0, 0, texW, texH, texW, texH);
        guiGraphics.setColor(1.0f, 1.0f, 1.0f, 1.0f);

        RenderSystem.disableBlend();
    }

    @Inject(method = "drawProgressBar", at = @At("HEAD"), cancellable = true)
    private void organellium$drawBar(GuiGraphics guiGraphics, int minX, int minY, int maxX, int maxY,
                                     float fadeAlpha, CallbackInfo ci) {
        if (SplashVisceral.ENABLED) {
            ci.cancel(); // la pinta la escena, al final del frame (ver organellium$render). (^-^)
        }
    }

    // --- Geometria de la barra: la MISMA que usa vanilla, replicada para poder pintarla al final. (u_u)

    @Unique
    private int organellium$barY(int h) {
        return (int) ((double) h * 0.8325);
    }

    @Unique
    private int organellium$barHalfWidth(int w, int h) {
        double d1 = Math.min((double) w * 0.75, (double) h) * 0.25;
        return (int) (d1 * 2.0);
    }

    @Unique
    private int organellium$barMinX(int w, int h) {
        return w / 2 - organellium$barHalfWidth(w, h);
    }

    @Unique
    private int organellium$barMaxX(int w, int h) {
        return w / 2 + organellium$barHalfWidth(w, h);
    }

    /**
     * Aparicion y desaparicion de la escena.
     *
     * POR QUE NO SE USA `fadeInStart`: vanilla solo lo pone cuando el overlay se crea con fade-in, y su
     * formula deja el alpha en CERO a los 2 s (se apagaba para siempre). Reloj propio: 400 ms de
     * aparicion, y la salida la manda `fadeOutStart` para que el efecto no desaparezca de golpe
     * cuando el overlay se retira. (o_O)
     */
    @Unique
    private float organellium$alpha(long now) {
        float in = organellium$fadeIn(now);
        float out = 1.0f;
        if (fadeOutStart > -1L) {
            out = 1.0f - Mth.clamp((now - fadeOutStart) / 1000.0f, 0.0f, 1.0f);
        }
        return in * out;
    }

    @Unique
    private float organellium$fadeIn(long now) {
        if (organellium$firstFrame < 0L) {
            return 1.0f;
        }
        return Mth.clamp((now - organellium$firstFrame) / 400.0f, 0.0f, 1.0f);
    }
}
