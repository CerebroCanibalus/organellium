// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// LA CADENCIA, LADO SERVIDOR: en singleplayer real el bucle del servidor espera el permiso que
// suelta el cliente al terminar SU tick (con tope de 4 ticks). `nextTickTimeNanos` se pone al
// dia para que el servidor no grite "Can't keep up!" cuando el cliente marca el ritmo. El
// @Redirect del managedBlock de vanilla despierta al servidor si estaba esperando cuando el
// cliente toma el mando. Con cadencia apagada o fuera de singleplayer, todo es vanilla. (o_-)
package team.visceral.organellium.glue.mixin.ritmo;

import net.minecraft.Util;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.glue.ritmo.Ritmo;

import java.util.function.BooleanSupplier;

@Mixin(MinecraftServer.class)
public abstract class MinecraftServerRitmoMixin {

    @Shadow protected long nextTickTimeNanos;

    @Inject(method = "waitUntilNextTick", at = @At("HEAD"), cancellable = true)
    private void ritmo$esperarPermisoDelCliente(CallbackInfo ci) {
        if (!Ritmo.cadenciaActiva() || !Ritmo.clienteManda()) {
            return;
        }
        MinecraftServer srv = (MinecraftServer) (Object) this;
        long tope = System.nanoTime()
                + Ritmo.maxEsperaNanos(srv.tickRateManager().nanosecondsPerTick());
        ((BlockableEventLoopRitmoAccessor) this).ritmo$runAllTasks();
        srv.managedBlock(() -> Ritmo.tryStartServerTick() || System.nanoTime() > tope);
        this.nextTickTimeNanos = Util.getNanos();
        ci.cancel();
    }

    @Redirect(method = "waitUntilNextTick",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;managedBlock(Ljava/util/function/BooleanSupplier;)V"))
    private void ritmo$despertarSiElClienteManda(MinecraftServer srv, BooleanSupplier condicion) {
        srv.managedBlock(() -> condicion.getAsBoolean() || Ritmo.clienteManda());
    }
}
