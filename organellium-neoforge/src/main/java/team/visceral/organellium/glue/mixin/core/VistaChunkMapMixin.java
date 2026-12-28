// [DELTA] LUMINA PERF (2026-12-21): sube el clamp de `ChunkMap.setServerViewDistance`.
//
// vanilla: `this.serverViewDistance = Mth.clamp(p_295758_, 2, 32);` (linea ~801 de ChunkMap).
// Con el 32 del clamp, aunque IntegratedServer escriba view=48 (viene de options.renderDistance
// por nuestro `DistanciaVista`), el servidor se queda en 32 y `getPlayerViewDistance` clampa el
// pedido a 32. Se cambia SOLO esa constante por `VistaServidor.topeChunkMap()`, que con el flag
// a 0 vale 32 (identico a vanilla). (o_-)
package team.visceral.organellium.glue.mixin.core;

import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import team.visceral.organellium.render.VistaServidor;

@Mixin(ChunkMap.class)
public abstract class VistaChunkMapMixin {

    @ModifyConstant(method = "setServerViewDistance", constant = @Constant(intValue = 32))
    private int organellium$topeVistaServidor(int original) {
        return VistaServidor.topeChunkMap(); // (o_-)
    }
}
