// [DELTA] LUMINA PERF (2026-12-21) - Sonda `[fases]`: fronteras de LevelRenderer y sus metodos.
package team.visceral.organellium.render.mixin.sonda;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.sonda.FasesFrame;

/**
 * [DELTA] LUMINA PERF (2026-12-21) - Marcas de `LevelRenderer.renderLevel` y de los metodos que
 * bordean las etapas de NeoForge: cielo, compileSections, nubes y clima. Las entidades, BE y
 * particulas no tienen metodo propio en vanilla 1.21.1: las bordea `RenderLevelStageEvent`
 * (`FasesFrame.etapa`). El setup y las capas del terreno se marcan dentro de los inyectores que ya
 * existian en `net.vulkanmod.mixin.chunk.LevelRendererMixin` (ahi el orden con `Perfil` es el
 * mismo punto de inyeccion y no depende del orden entre mixins). (o_-)
 */
@Mixin(LevelRenderer.class)
public abstract class FasesLevelRendererMixin {

    @Inject(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/Camera;"
            + "Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;"
            + "Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V", at = @At("HEAD"))
    private void organellium$lrInicio(DeltaTracker deltaTracker, boolean renderBlockOutline, Camera camera,
            GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f modelView, Matrix4f projection,
            CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.LR_INICIO); // (o_-)
    }

    @Inject(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/Camera;"
            + "Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;"
            + "Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V", at = @At("RETURN"))
    private void organellium$lrFin(DeltaTracker deltaTracker, boolean renderBlockOutline, Camera camera,
            GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f modelView, Matrix4f projection,
            CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.LR_FIN); // (o_-)
    }

    @Inject(method = "renderSky(Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;FLnet/minecraft/client/Camera;"
            + "ZLjava/lang/Runnable;)V", at = @At("HEAD"))
    private void organellium$skyInicio(Matrix4f modelView, Matrix4f projection, float partialTick,
            Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.SKY_INICIO); // (o_-)
    }

    @Inject(method = "renderSky(Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;FLnet/minecraft/client/Camera;"
            + "ZLjava/lang/Runnable;)V", at = @At("RETURN"))
    private void organellium$skyFin(Matrix4f modelView, Matrix4f projection, float partialTick,
            Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.SKY_FIN); // (o_-)
    }

    @Inject(method = "compileSections(Lnet/minecraft/client/Camera;)V", at = @At("HEAD"))
    private void organellium$compileInicio(Camera camera, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.COMPILE_INICIO); // (o_-)
    }

    @Inject(method = "compileSections(Lnet/minecraft/client/Camera;)V", at = @At("RETURN"))
    private void organellium$compileFin(Camera camera, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.COMPILE_FIN); // (o_-)
    }

    @Inject(method = "renderClouds(Lcom/mojang/blaze3d/vertex/PoseStack;Lorg/joml/Matrix4f;"
            + "Lorg/joml/Matrix4f;FDDD)V", at = @At("HEAD"))
    private void organellium$cloudsInicio(PoseStack poseStack, Matrix4f modelView, Matrix4f projection,
            float partialTick, double camX, double camY, double camZ, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.CLOUDS_INICIO); // (o_-)
    }

    @Inject(method = "renderClouds(Lcom/mojang/blaze3d/vertex/PoseStack;Lorg/joml/Matrix4f;"
            + "Lorg/joml/Matrix4f;FDDD)V", at = @At("RETURN"))
    private void organellium$cloudsFin(PoseStack poseStack, Matrix4f modelView, Matrix4f projection,
            float partialTick, double camX, double camY, double camZ, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.CLOUDS_FIN); // (o_-)
    }

    @Inject(method = "renderSnowAndRain(Lnet/minecraft/client/renderer/LightTexture;FDDD)V", at = @At("HEAD"))
    private void organellium$weatherInicio(LightTexture lightTexture, float partialTick, double camX,
            double camY, double camZ, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.WEATHER_INICIO); // (o_-)
    }

    @Inject(method = "renderSnowAndRain(Lnet/minecraft/client/renderer/LightTexture;FDDD)V", at = @At("RETURN"))
    private void organellium$weatherFin(LightTexture lightTexture, float partialTick, double camX,
            double camY, double camZ, CallbackInfo ci) {
        FasesFrame.marca(FasesFrame.WEATHER_FIN); // (o_-)
    }
}
