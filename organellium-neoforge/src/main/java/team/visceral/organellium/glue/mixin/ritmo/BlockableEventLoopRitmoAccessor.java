// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// ACCESOR de `runAllTasks` (protected en BlockableEventLoop): el mixin del servidor lo llama al
// entrar en el permiso de tick, igual que hace vanilla en `waitUntilNextTick`. (o_-)
package team.visceral.organellium.glue.mixin.ritmo;

import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(BlockableEventLoop.class)
public interface BlockableEventLoopRitmoAccessor {

    @Invoker("runAllTasks")
    void ritmo$runAllTasks();
}
