// [DELTA] (2026-10-27) S3-d ROBO DE COHORTE: el wake del DAG de generacion deja de ser
// depth-first serial. Verdad leida del vendor (build/_extract, 1.21.1):
//   ChunkMap.runGenerationTask(task) = worldgenMailbox.tell(message(center, () -> {
//       f = task.runUntilWait(); if (f != null) f.thenRun(() -> runGenerationTask(task)); }));
// El wake re-entra por el mailbox: cada capa del DAG = ~N mensajes pesados (1089 en r16)
// drenados por ~6 hilos => espera por hop ~= N*trabajo/threads, y con ~6 capas con barrida
// completa W ~= 20 s por chunk. Little: lambda = L/W = 1085/20 ~= 54 ch/s - el plateau
// medido al 100 % (el trabajo NO era el cuello: workerTime -48 % no movio la tasa). El cuello
// es la BARRIDA de la cola por capa.
//
// El corte: cuando el mensaje de X termina, ROBAR el bloque LADOxLADO alineado de X: ejecutar
// el runUntilWait de los vecinos del bloque aqui mismo (solo-avanzando, sin adjuntar wakes:
// la invariante "aparcada = vigilada" la sostiene el vanilla; el robo que completa una cadena
// se cubre con releaseClaim idempotente en el observe-mixin). Los 16 del bloque comparten la
// banda de dependencia: una barrida mueve el bloque y los mensajes del sorter se drenan como
// no-ops. Trabajo conservado; round-trips por capa ~= N/LADO^2.
//
// Hilo: todo dentro del mensaje del mailbox = worker thread vanilla (no el servidor).
// Serializacion: tira ReentrantLock por chunk-key; vanilla lock() antes de correr su runnable
// (para que un robo rival no lo pise), robo solo tryLock (nunca bloquea => sin hold-and-wait,
// sin deadlock: los robos son secuenciales y el propio chunk se salta).
//
// Estado en OrganelliumDispatchCohorte (los statics NO pueden vivir en clase mixin:
// InvalidMixinException, pagado en el smoke de hoy). Flag `organellium.dispatch.cohorte`
// default OFF (con OFF este wrapper envuelve y pasa: lectura estatica + original.call).
// Senal de fuego: `[cohorte] robos=` cada 4096 + [MixinGate] APLICADO del plugin. (⌒‿⌒)
package team.visceral.organellium.worldgen.mixin.server;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskPriorityQueueSorter;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import team.visceral.organellium.worldgen.OrganelliumDispatchCohorte;

@Mixin(ChunkMap.class)
public abstract class ChunkMapCohortStealMixin {

    @WrapOperation(method = "runGenerationTask",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ChunkTaskPriorityQueueSorter;message("
                            + "Lnet/minecraft/server/level/GenerationChunkHolder;"
                            + "Ljava/lang/Runnable;)"
                            + "Lnet/minecraft/server/level/ChunkTaskPriorityQueueSorter$Message;"))
    private ChunkTaskPriorityQueueSorter.Message<Runnable> organellium$despertoEnLote(
            GenerationChunkHolder center, Runnable vanilla,
            Operation<ChunkTaskPriorityQueueSorter.Message<Runnable>> original) {
        if (!OrganelliumDispatchCohorte.ACTIVO) {
            return original.call(center, vanilla);
        }
        ChunkPos p = center.getPos();
        long key = ChunkPos.asLong(p.x, p.z);
        Runnable compuesta = () -> {
            ReentrantLock l = OrganelliumDispatchCohorte.lockDe(key);
            l.lock();
            try {
                vanilla.run();
            } finally {
                l.unlock();
            }
            organellium$robarBloque(p);
        };
        return original.call(center, compuesta);
    }

    /**
     * Roba el bloque alineado de `p` (excepto `p`: su vanilla ya corrio arriba). tryLock:
     * ocupado => se omite y el vecino se servira en su propia barrida (sin perdida de
     * correccion). Solo-avanzando: el resultado de runUntilWait se tira a proposito - adjuntar
     * un wake nuevo duplicaria la vigilancia del vecino (bug hermano del gate que nunca se
     * encendio: la invariante la sostiene vanilla).
     */
    @Unique
    private void organellium$robarBloque(ChunkPos p) {
        int lado = OrganelliumDispatchCohorte.LADO;
        int bx = p.x & ~(lado - 1);
        int bz = p.z & ~(lado - 1);
        for (int dz = 0; dz < lado; dz++) {
            for (int dx = 0; dx < lado; dx++) {
                int sx = bx + dx;
                int sz = bz + dz;
                if (sx == p.x && sz == p.z) {
                    continue;
                }
                long k = ChunkPos.asLong(sx, sz);
                ReentrantLock l = OrganelliumDispatchCohorte.lockDe(k);
                if (!l.tryLock()) {
                    OrganelliumDispatchCohorte.SALTOS_POR_OCUPADO.incrementAndGet();
                    continue;
                }
                try {
                    ChunkGenerationTask t = OrganelliumDispatchCohorte.VISTOS.get(k);
                    if (t == null) {
                        OrganelliumDispatchCohorte.SIN_TAREA.incrementAndGet();
                        continue;
                    }
                    // Progresso real = el status persistido del holder AVANZA por el robo.
                    // Contar llamadas (robos) sin esto es el hermano del "BIOMES mide SUBMIT":
                    // actividad no es avance. (μ_μ)
                    net.minecraft.world.level.chunk.status.ChunkStatus antes =
                            t.getCenter().getPersistedStatus();
                    t.runUntilWait();
                    net.minecraft.world.level.chunk.status.ChunkStatus despues =
                            t.getCenter().getPersistedStatus();
                    boolean avanza = despues != null && despues != antes
                            && (antes == null || despues.isAfter(antes));
                    if (avanza) {
                        OrganelliumDispatchCohorte.AVANZADOS.incrementAndGet();
                    } else {
                        OrganelliumDispatchCohorte.NOOPS.incrementAndGet();
                    }
                    long tot = OrganelliumDispatchCohorte.ROBOS.incrementAndGet();
                    if (tot % 4096 == 1) {
                        OrganelliumDispatchCohorte.LOGGER.info(
                                "[cohorte] robos={} AVANZADOS={} noops={} ocupados={} "
                                        + "sin_tarea={} lado={}",
                                tot, OrganelliumDispatchCohorte.AVANZADOS.get(),
                                OrganelliumDispatchCohorte.NOOPS.get(),
                                OrganelliumDispatchCohorte.SALTOS_POR_OCUPADO.get(),
                                OrganelliumDispatchCohorte.SIN_TAREA.get(), lado);
                    }
                } catch (Throwable e) {
                    // Romper el worldgen NO es opcion: el fallo degrada a vanilla (el vecino
                    // se re-encola solo en su proximo mensaje; la vigilancia nunca dependio
                    // del robo).
                    if (OrganelliumDispatchCohorte.FALLOS.incrementAndGet() <= 5) {
                        OrganelliumDispatchCohorte.LOGGER.error(
                                "[cohorte] robo fallido (degradado a vanilla)", e);
                    }
                } finally {
                    l.unlock();
                }
            }
        }
    }
}
