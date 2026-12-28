// [DELTA] CALMA (2026-12-19) - Module: neoforge
//
// EL UNICO ENGANCHE DE LA CALMA: `net.minecraft.Util`.
//   - `getMaxThreads()` devuelve el techo de la Calma (`Calma.hilosMax()`), que conserva el
//     contrato de `-Dmax.bg.threads` de vanilla; `makeExecutor` sigue clampeando a nucleos-1.
//   - La construccion del `ForkJoinPool` del pool de fondo se redirige para ENVOLVER su fabrica de
//     hilos y fijar la prioridad (si `Calma.prioridad() > 0`). El nombre y el `onTermination` del
//     anonimo de vanilla se conservan: la fabrica original se llama tal cual y solo se toca la
//     prioridad del hilo antes de arrancarlo.
// Con las dos perillas a 0 las dos ramas devuelven EXACTAMENTE lo de vanilla. (o_-)
package team.visceral.organellium.glue.mixin.core;

import net.minecraft.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.glue.bootstrap.Calma;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;

@Mixin(Util.class)
public abstract class UtilCalmaMixin {

    @Inject(method = "getMaxThreads", at = @At("HEAD"), cancellable = true)
    private static void organellium$calmaHilos(CallbackInfoReturnable<Integer> cir) {
        cir.setReturnValue(Calma.hilosMax());
    }

    @Redirect(method = "makeExecutor",
            at = @At(value = "NEW",
                    target = "(ILjava/util/concurrent/ForkJoinPool$ForkJoinWorkerThreadFactory;"
                            + "Ljava/lang/Thread$UncaughtExceptionHandler;Z)"
                            + "Ljava/util/concurrent/ForkJoinPool;"))
    private static ForkJoinPool organellium$calmaPrioridad(int paralelismo,
                                                         ForkJoinPool.ForkJoinWorkerThreadFactory fabrica,
                                                         Thread.UncaughtExceptionHandler manejador,
                                                         boolean asincrono) {
        int prio = Calma.prioridad();
        if (prio <= 0) {
            return new ForkJoinPool(paralelismo, fabrica, manejador, asincrono); // (^o^)
        }
        final ForkJoinPool.ForkJoinWorkerThreadFactory envuelta = pool -> {
            ForkJoinWorkerThread hilo = fabrica.newThread(pool);
            if (hilo != null) {
                try {
                    hilo.setPriority(prio);
                } catch (Throwable ignored) {
                    // un SecurityManager podria negarlo: se sigue con la prioridad heredada (o_-)
                }
            }
            return hilo;
        };
        return new ForkJoinPool(paralelismo, envuelta, manejador, asincrono); // (^_^)
    }
}
