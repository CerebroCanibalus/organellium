// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.mixin.chunk;

import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.render.chunk.TerrainRenderState;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.framegraph.Phase;
import net.vulkanmod.vulkan.FrameTimer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.pass.MainPass;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.SortedSet;
import java.util.function.IntConsumer;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {

    @Shadow @Final
    private RenderBuffers renderBuffers;

    @Shadow @Final
    private Long2ObjectMap<SortedSet<BlockDestructionProgress>> destructionProgress;

    @Unique
    private WorldRenderer volcanic$worldRenderer;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void init(Minecraft minecraft, EntityRenderDispatcher entityRenderDispatcher, BlockEntityRenderDispatcher blockEntityRenderDispatcher, RenderBuffers renderBuffers, CallbackInfo ci) {
        this.volcanic$worldRenderer = WorldRenderer.init(this.renderBuffers);
    }

    @Inject(method = "setLevel", at = @At("RETURN"))
    private void setLevel(ClientLevel clientLevel, CallbackInfo ci) {
        this.volcanic$worldRenderer.setLevel(clientLevel);
    }

    @Inject(method = "allChanged", at = @At("RETURN"))
    private void onAllChanged(CallbackInfo ci) {
        this.volcanic$worldRenderer.allChanged();
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;checkPoseStack(Lcom/mojang/blaze3d/vertex/PoseStack;)V", ordinal = 1, shift = At.Shift.BEFORE))
    private void renderBlockEntities(DeltaTracker deltaTracker, boolean bl, Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f matrix4f, Matrix4f matrix4f2, CallbackInfo ci) {
        Vec3 pos = camera.getPosition();
        PoseStack poseStack = new PoseStack();

        this.volcanic$worldRenderer.renderBlockEntities(
                poseStack,
                pos.x(), pos.y(), pos.z(),
                this.destructionProgress,
                deltaTracker.getGameTimeDeltaPartialTick(false)
        );

        volcanic$renderEntityShadows(camera, deltaTracker);
    }

    @Unique
    private void volcanic$renderEntityShadows(Camera camera, DeltaTracker deltaTracker) {
        net.vulkanmod.config.Config cfg = net.vulkanmod.Initializer.CONFIG;
        if (!cfg.shadowsEnabled)
            return;
        // [DELTA] F-SUN (2026-10-19): las ENTIDADES tienen que entrar en el shadow map del sol
        // (=> silueta real de los mobs). El gate original exigia el camino de radiancia del vendor
        // (`isCamille()`), que en nuestra config esta apagado. Ahora Organellium puede pedirlo con su
        // propio flag y el camino del vendor se queda igual.
        if (!cfg.isCamille() && !team.visceral.organellium.render.lighting.SunShadow.ENABLED)
            return;
        // [DELTA] F-SUN (2026-10-19): con nuestro flag, las entidades ya se metieron en el shadow map
        // ANTES de dibujar el terreno (`DefaultMainPass.renderEntityCasters`, en FRAME_START): si se
        // metieran aqui, llegarian TARDE => el terreno se dibujaria sin su silueta.
        if (team.visceral.organellium.render.lighting.SunShadow.ENABLED) {
            return;
        }

        Vec3 pos = camera.getPosition();
        float partialTick = deltaTracker.getGameTimeDeltaPartialTick(false);
        PoseStack shadowPose = new PoseStack();

        Runnable casters = cfg.entityShadows
                ? () -> this.volcanic$worldRenderer.renderShadowCasters(shadowPose, pos.x(), pos.y(), pos.z(), partialTick) : null;

        IntConsumer tint = cfg.coloredShadows
                ? (int cascade) -> this.volcanic$worldRenderer.renderShadowTint(cascade,
                        VRenderSystem.shadowCamX,
                        VRenderSystem.shadowCamY,
                        VRenderSystem.shadowCamZ) : null;

        if (casters == null && tint == null)
            return;

        Renderer.getInstance().getMainPass().renderEntityShadows(casters, tint);
    }

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void prepareLevelRenderState(DeltaTracker deltaTracker, boolean bl, Camera camera, GameRenderer gameRenderer, LightTexture lightTexture, Matrix4f matrix4f, Matrix4f matrix4f2, CallbackInfo ci) {
        // [DELTA v8] El snapshot de matrices "prev" tambien lo necesita el TAA (AA del menu),
        // no solo el post-shader: sin el, FogPrevMVP queda en CERO y la reproyeccion muere.
        if (DefaultMainPass.postShaderActive() || net.vulkanmod.render.aa.GaussianAA.taaActive()) {
            VRenderSystem.snapshotPrevFrameMatrices();
        }
        volcanic$prepareWorldPassRenderState();
    }

    @Inject(method = "setupRender", at = @At("HEAD"))
    private void setupRender(Camera camera, Frustum frustum, boolean isCapturedFrustum, boolean spectator, CallbackInfo ci) {
        FrameTimer timer = FrameTimer.instance();
        long t = timer != null ? System.nanoTime() : 0;
        // [DELTA] DISECCION (2026-12-20): el culling/grafo como pieza de TOPE del CPU (`Perfil.SETUP`). (o_-)
        long tPerfil = team.visceral.organellium.render.sonda.Perfil.t();
        // [DELTA] LUMINA PERF (2026-12-21): `setup_total` de la sonda `[fases]` = este bloque. (o_-)
        team.visceral.organellium.render.sonda.FasesFrame.marca(
                team.visceral.organellium.render.sonda.FasesFrame.SETUP_INICIO);

        this.volcanic$worldRenderer.setupRenderer(camera, frustum, isCapturedFrustum, spectator);

        team.visceral.organellium.render.sonda.FasesFrame.marca(
                team.visceral.organellium.render.sonda.FasesFrame.SETUP_FIN); // [DELTA] LUMINA PERF (2026-12-21) (o_-)
        if (timer != null) timer.addSetupNanos(System.nanoTime() - t);
        team.visceral.organellium.render.sonda.Perfil.suma(
                team.visceral.organellium.render.sonda.Perfil.SETUP, tPerfil);
    }

    @Inject(method = "renderSectionLayer", at = @At("HEAD"))
    private void renderSectionLayer(RenderType renderType, double camX, double camY, double camZ, Matrix4f modelView, Matrix4f projectionMatrix, CallbackInfo ci) {
        // [DELTA] LUMINA PERF (2026-12-21): `terreno` (capa) y `resto_capa` de la sonda `[fases]`. (o_-)
        team.visceral.organellium.render.sonda.FasesFrame.marca(
                team.visceral.organellium.render.sonda.FasesFrame.CAPA_INICIO);
        FrameTimer timer = FrameTimer.instance();
        long t = timer != null ? System.nanoTime() : 0;
        VRenderSystem.captureExternalLodViewMatrix(modelView);
        boolean postShader = DefaultMainPass.postShaderActive();

        if (renderType == RenderType.translucent()) {
            Renderer.getInstance().getMainPass().captureOpaqueDepth();
            if (postShader) {
                Renderer.getInstance().getMainPass()
                        .prepareMaterialBuffer(camX, camY, camZ, modelView, projectionMatrix);

                try (MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
                    volcanic$getMainPass().getFrameGraph().get().execute(
                            Phase.MID_RENDER,
                            Renderer.getCommandBuffer(), stack, name -> null, () -> {});
                }
            }
        }

        // [DELTA v8] CAUSA RAIZ del "TAA corre pero no acumula": esta captura (MVP actual,
        // MVP inverso y posicion de camara) estaba SOLO con post-shader. Sin ella el TAA
        // recibia FogInvMVPMat y FogCameraPos en CERO => world.w = 0 => reproyeccion muerta
        // => feedback 0 en TODO el terreno => jitter sin acumulador (temblor).
        if (postShader || net.vulkanmod.render.aa.GaussianAA.taaActive())
            VRenderSystem.captureWorldViewMatrix(modelView, camX, camY, camZ);

        this.volcanic$worldRenderer.renderSectionLayer(renderType, camX, camY, camZ, modelView, projectionMatrix);
        // [DELTA] MERMA (2026-12-22): el terreno lejano (mismo generador, paso s) se dibuja en las
        // capas opaca y translucida, despues del terreno cercano. (o_-)
        team.visceral.organellium.render.merma.MermaGestor.INSTANCIA
                .alRenderizarCapa(renderType, camX, camY, camZ);
        team.visceral.organellium.render.sonda.FasesFrame.marca(
                team.visceral.organellium.render.sonda.FasesFrame.CAPA_FIN); // [DELTA] LUMINA PERF (2026-12-21) (o_-)
        if (timer != null) timer.addTerrainNanos(System.nanoTime() - t);
    }

    @Inject(method = "renderSnowAndRain", at = @At("HEAD"))
    private void prepareWeatherRenderState(LightTexture lightTexture, float partialTick, double camX, double camY, double camZ, CallbackInfo ci) {
        volcanic$prepareWorldPassRenderState();
    }

    @Inject(method = "renderSky", at = @At("HEAD"))
    private void prepareSkyRenderState(Matrix4f modelView, Matrix4f projection, float partialTick, Camera camera, boolean isFoggy, Runnable skyFogSetup, CallbackInfo ci) {
        volcanic$prepareWorldPassRenderState();
        // [DELTA] fix banda naranja del atardecer (2026-10-13): el fan del glow del Sol
        // (LevelRenderer.renderSky -> TRIANGLE_FAN POSITION_COLOR con alfa 0 en el borde)
        // se dibuja con enableBlend() pero HEREDA un blend func stale (ONE,ZERO) del frame
        // previo -> su alfa no se aplica y sale un disco/banda naranja solida en vez del
        // degradado radial. Se restaura el default (SRC_ALPHA/ONE_MINUS_SRC_ALPHA) antes
        // del cielo; el disco del cielo va sin blend (no lo afecta).
        com.mojang.blaze3d.systems.RenderSystem.defaultBlendFunc();
    }

    @Inject(method = "renderClouds", at = @At("HEAD"))
    private void prepareCloudRenderState(PoseStack poseStack, Matrix4f modelView, Matrix4f projection, float partialTick, double camX, double camY, double camZ, CallbackInfo ci) {
        volcanic$prepareWorldPassRenderState();
    }

    @Inject(method = "renderWorldBorder", at = @At("HEAD"))
    private void prepareWorldBorderRenderState(Camera camera, CallbackInfo ci) {
        volcanic$prepareWorldPassRenderState();
    }

    @Inject(method = "renderDebug", at = @At("HEAD"))
    private void prepareDebugRenderState(PoseStack poseStack, MultiBufferSource bufferSource, Camera camera, CallbackInfo ci) {
        volcanic$prepareWorldPassRenderState();
    }

    @Unique
    private void volcanic$prepareWorldPassRenderState() {
        TerrainRenderState.prepareWorldTerrainState();
    }

    @Unique
    private MainPass volcanic$getMainPass() {
        return Renderer.getInstance().getMainPass();
    }

    @Inject(method = "applyFrustum", at = @At("HEAD"), cancellable = true)
    private void skipVanillaSectionCollection(Frustum frustum, CallbackInfo ci) {
        ci.cancel();
    }

    @Inject(method = "isSectionCompiled", at = @At("HEAD"), cancellable = true)
    public void isSectionCompiled(BlockPos blockPos, CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(this.volcanic$worldRenderer.isSectionCompiled(blockPos));
    }

    @Inject(method = "onChunkLoaded", at = @At("HEAD"), cancellable = true)
    public void onChunkLoaded(ChunkPos chunkPos, CallbackInfo ci) {
        ci.cancel();
    }

    @Inject(method = "setSectionDirty(IIIZ)V", at = @At("HEAD"))
    private void setSectionDirty(int x, int y, int z, boolean flag, CallbackInfo ci) {
        this.volcanic$worldRenderer.setSectionDirty(x, y, z, flag);
    }

    // [DELTA] (2026-10-29) Paso 6 (H3): las DOS puertas por las que entra un cambio de bloques.
    // `setBlocksDirty` cubre fill/explosiones/actualizaciones de seccion y `setBlockDirty` el
    // setblock suelto; ninguna de las dos pasa el flag como "importante", asi que el ambito se
    // marca aqui y `setSectionDirty` lo consume. (^-^)
    @Inject(method = "setBlocksDirty(IIIIII)V", at = @At("HEAD"))
    private void beginBlocksDirty(int x0, int y0, int z0, int x1, int y1, int z1, CallbackInfo ci) {
        this.volcanic$worldRenderer.beginBlockChange();
    }

    @Inject(method = "setBlocksDirty(IIIIII)V", at = @At("RETURN"))
    private void endBlocksDirty(int x0, int y0, int z0, int x1, int y1, int z1, CallbackInfo ci) {
        this.volcanic$worldRenderer.endBlockChange();
    }

    @Inject(method = "setBlockDirty(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;)V",
            at = @At("HEAD"))
    private void beginBlockDirty(BlockPos pos, net.minecraft.world.level.block.state.BlockState oldState,
                                 net.minecraft.world.level.block.state.BlockState newState, CallbackInfo ci) {
        this.volcanic$worldRenderer.beginBlockChange();
    }

    @Inject(method = "setBlockDirty(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/block/state/BlockState;)V",
            at = @At("RETURN"))
    private void endBlockDirty(BlockPos pos, net.minecraft.world.level.block.state.BlockState oldState,
                               net.minecraft.world.level.block.state.BlockState newState, CallbackInfo ci) {
        this.volcanic$worldRenderer.endBlockChange();
    }

    @Inject(method = "getSectionStatistics", at = @At("HEAD"), cancellable = true)
    public void getSectionStatistics(CallbackInfoReturnable<String> cir) {
        cir.setReturnValue(this.volcanic$worldRenderer.getChunkStatistics());
    }

    @Inject(method = "hasRenderedAllSections", at = @At("HEAD"), cancellable = true)
    public void hasRenderedAllSections(CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(!this.volcanic$worldRenderer.graphNeedsUpdate() && this.volcanic$worldRenderer.getTaskDispatcher().isIdle());
    }

    @Inject(method = "countRenderedSections", at = @At("HEAD"), cancellable = true)
    public void countRenderedSections(CallbackInfoReturnable<Integer> cir) {
        cir.setReturnValue(this.volcanic$worldRenderer.getVisibleSectionsCount());
    }

    @Redirect(method = "renderWorldBorder", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;getDepthFar()F"))
    private float getRenderDistanceZFar(GameRenderer instance) {
        return instance.getRenderDistance() * 4F;
    }

}
