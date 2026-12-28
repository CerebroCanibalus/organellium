// [DELTA] CULLING 2.0 (2026-12-20) - F5: la particula nace siempre; el cull es por frame.
package net.vulkanmod.mixin.render.particle;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.culling.CullFlags;
import net.vulkanmod.render.culling.CullProbe;
import net.vulkanmod.render.culling.ParticleCull;
import net.vulkanmod.vulkan.Renderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.Queue;
import java.util.function.Predicate;

@Mixin(ParticleEngine.class)
public class ParticleEngineMixin {

    @Shadow @Final private Map<ParticleRenderType, Queue<Particle>> particles;

    @Unique private long organellium$tickStart;
    @Unique private int organellium$vivasTick;
    @Unique private long organellium$renderStart;
    @Unique private int organellium$vivasRender;

    @Inject(method = "add", at = @At("HEAD"), cancellable = true)
    private void onAdd(Particle particle, CallbackInfo ci) {
        boolean descartada = this.shouldCullAndPrioritize(particle);
        CullProbe.particulaAdd(descartada);
        ParticleCull.nueva(descartada);
        if (descartada) {
            ci.cancel();
        }
    }

    // [DELTA] CULLING 2.0 F5 (2026-12-20): medicion CPU de tick() para el gate de simulacion. (o_-)
    @Inject(method = "tick", at = @At("HEAD"))
    private void organellium$tickHead(CallbackInfo ci) {
        if (net.vulkanmod.render.culling.CullFlags.LOG) {
            this.organellium$tickStart = System.nanoTime();
            int vivas = 0;
            for (Queue<Particle> q : this.particles.values()) {
                if (q != null) vivas += q.size();
            }
            this.organellium$vivasTick = vivas;
        }
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void organellium$tickReturn(CallbackInfo ci) {
        if (net.vulkanmod.render.culling.CullFlags.LOG) {
            ParticleCull.registrarTick(System.nanoTime() - this.organellium$tickStart,
                    this.organellium$vivasTick, this.organellium$vivasTick);
        }
    }

    private boolean shouldCullAndPrioritize(Particle particle) {
        if (CullFlags.PARTICLES) {
            // [DELTA] CULLING 2.0 F5 (2026-12-20): FUERA el descarte por mirada/distancia/64-por-clase
            // al nacer. Solo se descarta lo que nace absurdamente lejos de la vista; el tope de
            // simulacion opcional es por clase, contado, nunca por camara. (o_-)
            Minecraft mc = Minecraft.getInstance();
            Camera camera = mc.gameRenderer.getMainCamera();
            Vec3 cameraPos = camera.getPosition();
            double dx = ((ParticleAccessor) particle).getX() - cameraPos.x;
            double dy = ((ParticleAccessor) particle).getY() - cameraPos.y;
            double dz = ((ParticleAccessor) particle).getZ() - cameraPos.z;
            double distSq = dx * dx + dy * dy + dz * dz;
            double limite = (mc.options.getEffectiveRenderDistance() * 16.0 + 64.0);
            if (distSq > limite * limite) {
                return true;
            }
            if (CullFlags.PARTICLE_SIM_CAP > 0) {
                Queue<Particle> queue = this.particles.get(particle.getRenderType());
                if (queue != null) {
                    Class<?> cls = particle.getClass();
                    int n = 0;
                    for (Particle p : queue) {
                        if (p.getClass() == cls) n++;
                    }
                    if (n >= CullFlags.PARTICLE_SIM_CAP) {
                        return true;
                    }
                }
            }
            return false;
        }
        return this.shouldCullLegacy(particle);
    }

    private boolean shouldCullLegacy(Particle particle) {
        int cullingMode = Initializer.CONFIG.particleCulling;
        if (cullingMode == 0) {
            return false;
        }

        Minecraft mc = Minecraft.getInstance();
        Camera camera = mc.gameRenderer.getMainCamera();
        Vec3 cameraPos = camera.getPosition();

        double dx = ((ParticleAccessor) particle).getX() - cameraPos.x;
        double dy = ((ParticleAccessor) particle).getY() - cameraPos.y;
        double dz = ((ParticleAccessor) particle).getZ() - cameraPos.z;
        double distSq = dx * dx + dy * dy + dz * dz;

        double maxDistSq;
        double protectedDistSq;
        double minDot;
        int maxCount;

        if (cullingMode == 1) {
            maxDistSq = 48.0 * 48.0;
            protectedDistSq = 10.0 * 10.0;
            minDot = 0.5;
            maxCount = 128;
        } else if (cullingMode == 2) {
            maxDistSq = 32.0 * 32.0;
            protectedDistSq = 8.0 * 8.0;
            minDot = 0.707;
            maxCount = 64;
        } else {
            maxDistSq = 16.0 * 16.0;
            protectedDistSq = 5.0 * 5.0;
            minDot = 0.866;
            maxCount = 24;
        }

        if (distSq <= protectedDistSq) {
            return false;
        }

        if (distSq > maxDistSq) {
            return true;
        }

        org.joml.Vector3f lookVec = camera.getLookVector();
        double dist = Math.sqrt(distSq);
        if (dist > 0.01) {
            double dot = (dx * lookVec.x + dy * lookVec.y + dz * lookVec.z) / dist;
            if (dot < minDot) {
                return true;
            }
        }

        ParticleRenderType renderType = particle.getRenderType();
        Queue<Particle> queue = this.particles.get(renderType);
        if (queue == null) {
            return false;
        }

        Class<?> particleClass = particle.getClass();
        int sameTypeCount = 0;
        for (Particle p : queue) {
            if (p.getClass() == particleClass) {
                sameTypeCount++;
            }
        }

        return sameTypeCount >= maxCount;
    }

    // [DELTA] CULLING 2.0 F5 (2026-12-20): reset del presupuesto por frame al entrar al render. (o_-)
    @Inject(method = "render(Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;Ljava/util/function/Predicate;)V",
            at = @At("HEAD"))
    private void organellium$renderHead(LightTexture lightTexture, Camera camera, float partialTick,
                                        Frustum frustum, Predicate<ParticleRenderType> predicate,
                                        CallbackInfo ci) {
        int cola = 0;
        for (Queue<Particle> q : this.particles.values()) {
            if (q != null) {
                cola += q.size();
            }
        }
        ParticleCull.beginFrame(Renderer.getCurrentFrame(), cola);
        if (net.vulkanmod.render.culling.CullFlags.LOG) {
            this.organellium$renderStart = System.nanoTime();
            this.organellium$vivasRender = cola;
        }
    }

    @Inject(method = "render(Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;Ljava/util/function/Predicate;)V",
            at = @At("RETURN"))
    private void organellium$renderReturn(LightTexture lightTexture, Camera camera, float partialTick,
                                          Frustum frustum, Predicate<ParticleRenderType> predicate,
                                          CallbackInfo ci) {
        if (net.vulkanmod.render.culling.CullFlags.LOG) {
            ParticleCull.registrarRender(System.nanoTime() - this.organellium$renderStart,
                    this.organellium$vivasRender);
        }
    }

    // [DELTA] CULLING 2.0 F5: la llamada a frustum.isVisible por particula pasa por VisibilityState
    // + Hi-Z del frame + presupuesto con histeresis. (o_-)
    @Redirect(method = "render(Lnet/minecraft/client/renderer/LightTexture;Lnet/minecraft/client/Camera;FLnet/minecraft/client/renderer/culling/Frustum;Ljava/util/function/Predicate;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/culling/Frustum;isVisible(Lnet/minecraft/world/phys/AABB;)Z"))
    private boolean organellium$visible(Frustum frustum, AABB aabb) {
        return ParticleCull.visible(frustum, aabb);
    }
}
