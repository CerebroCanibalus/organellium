// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// LA CADENCIA, LADO CLIENTE: en singleplayer real (`IntegratedServer` sin publicar) el cliente
// lleva el reloj: al empezar su tick espera (si hace falta) que el servidor haya terminado el
// suyo, y al terminarlo le suelta UN permiso. Al final del tick recupera el partial tick para que
// el frame que hizo tick no dibuje en el pasado. Fuera de singleplayer (o con el flag apagado) se
// desactiva la cadencia y todo sigue vanilla. (o_-)
package team.visceral.organellium.render.mixin.ritmo;

import net.minecraft.Util;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.glue.ritmo.Ritmo;
import team.visceral.organellium.render.ritmo.ITimerRitmo;

@Mixin(Minecraft.class)
public abstract class MinecraftRitmoMixin {

    @Shadow @Nullable public ClientLevel level;
    @Shadow @Nullable public LocalPlayer player;
    @Shadow @Final private DeltaTracker.Timer timer;
    @Shadow @Nullable public abstract IntegratedServer getSingleplayerServer();

    @Inject(method = "tick", at = @At("HEAD"))
    private void ritmo$cadenciaAntesDelTick(CallbackInfo ci) {
        if (!Ritmo.cadenciaActiva()) {
            return;
        }
        IntegratedServer srv = this.getSingleplayerServer();
        boolean puede = srv != null && srv.isSingleplayer() && !srv.isPublished()
                && this.level != null && this.player != null
                && !srv.tickRateManager().isSprinting();
        if (!puede) {
            Ritmo.desactivarCadencia();
            return;
        }
        if (!Ritmo.clienteManda()) {
            Ritmo.activarCadencia();
            return;
        }
        long tope = System.nanoTime()
                + Ritmo.maxEsperaNanos(srv.tickRateManager().nanosecondsPerTick());
        Minecraft mc = (Minecraft) (Object) this;
        mc.managedBlock(() -> !Ritmo.debeEsperar() || System.nanoTime() > tope);
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void ritmo$cadenciaDespuesDelTick(CallbackInfo ci) {
        if (!Ritmo.cadenciaActiva() || !Ritmo.clienteManda()) {
            return;
        }
        Ritmo.permitirSiguienteTickServidor();
        if (this.timer instanceof ITimerRitmo reloj) {
            reloj.ritmo$recuperar(Util.getMillis());
        }
    }
}
