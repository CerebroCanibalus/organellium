// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.mixin.world.map;

import team.visceral.organellium.render.bridge.cauce.metrics.ChunkLifecycleMetrics;
import team.visceral.organellium.render.chunk.map.ChunkStatus;
import team.visceral.organellium.render.chunk.map.ChunkTrackerHolder;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public class ClientPlayNetworkHandlerMixin {
    @Shadow
    private ClientLevel level;

    /**
     * [DELTA] 2026-10-20 - LA MARCA "RECIBIDO" VA EN EL HEAD, NO EN EL RETURN.
     *
     * <p><b>El bug que esto arregla (medido, no supuesto)</b>: con la marca en el RETURN, la
     * cadena quedaba INVERTIDA. `handleLevelChunkWithLight` procesa el paquete y dentro llama a
     * `ClientLevel.onChunkLoaded` => ese es el momento en que el chunk "esta listo" (la marca
     * "ready"). O sea: la marca "ready" ocurre DURANTE el procesamiento del paquete, y la marca
     * "recibido" (en el RETURN) ocurre DESPUES. Resultado: el snapshot lo crea el hook "ready"
     * con `received = 0` => la latencia NUNCA se mide => la linea [Cauce] no se loguea.
     *
     * <p>Evidencia (corrida con el backend canonico Vulkan, 2026-10-20):
     * {@code ESLABONES: paquete=242 ready=242 (conReceived=0)} => los dos hooks disparan, pero
     * nunca se cruzan => 0 muestras.</p>
     *
     * <p>Con la marca en el HEAD, el orden es "paquete recibido -> chunk cargado" (que es la
     * latencia que el jugador siente) en los DOS backends.</p>
     */
    @Inject(method = "handleLevelChunkWithLight", at = @At("HEAD"))
    private void onChunkDataReceived(ClientboundLevelChunkWithLightPacket packet, CallbackInfo ci) {
        ChunkLifecycleMetrics.getInstance().recordChunkReceived(this.level, packet.getX(), packet.getZ());
    }

    @Inject(
            method = "applyLightData",
            at = @At("RETURN")
    )
    private void onLightDataReceived(int x, int z, ClientboundLightUpdatePacketData data, CallbackInfo ci) {
        ChunkTrackerHolder.get(this.level)
                .onChunkStatusAdded(x, z, ChunkStatus.FLAG_HAS_LIGHT_DATA);
    }

    @Inject(method = "handleForgetLevelChunk", at = @At("RETURN"))
    private void onChunkUnloadPacket(ClientboundForgetLevelChunkPacket packet, CallbackInfo ci) {
        ChunkTrackerHolder.get(this.level)
                .onChunkStatusRemoved(packet.pos().x, packet.pos().z, ChunkStatus.FLAG_ALL);
    }
}
