// [DELTA] Enganche de la segunda pasada del LOD: cada chunk que carga deja sus alturas reales.
//
// POR QUE UN EVENTO: `ChunkEvent.Load` es el punto de extension oficial de NeoForge para "este chunk
// ya esta", y corre en el hilo del servidor, que es donde el chunk es estable. Un mixin sobre el
// cargador seria mas fragil y no daria nada mas. (o_-)
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.ChunkEvent;

import team.visceral.organellium.Organellium;

/**
 * [DELTA] (2026-10-30) Captura las alturas superficiales de cada chunk real para
 * {@link SnapshotChunks}. Ver la cabecera de esa clase.
 */
@EventBusSubscriber(modid = Organellium.MODID, bus = EventBusSubscriber.Bus.GAME)
public final class SnapshotChunksHook {

    private SnapshotChunksHook() {
    }

    @SubscribeEvent
    public static void onChunkLoad(ChunkEvent.Load event) {
        if (!SnapshotChunks.ON) {
            return;
        }

        // Solo servidor: el productor del LOD corre en el hilo del servidor y el cliente no lo
        // consulta. Capturar en los dos lados seria el doble de memoria para nada. (x_x)
        if (!(event.getLevel() instanceof ServerLevel)) {
            return;
        }

        if (!(event.getChunk() instanceof LevelChunk chunk)) {
            return;
        }

        SnapshotChunks.capturar(chunk);
    }
}
