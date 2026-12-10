// [DELTA] MEMORIA (2026-12-10) - Module: neoforge
//
// LA COPIA DEL MAPA DE LUZ DE BLOQUE DEJA DE CLONAR EL INDICE.
//
// Mismo arreglo que el de cielo (`MapaDeLuzCieloMixin`): `BlockDataLayerStorageMap.copy()` era
// `new BlockDataLayerStorageMap(map.clone())`. El clon se redirige a un mapa vacio y la copia
// comparte el `MapaGuia` del padre. Esta capa no tiene `topSections`, asi que la copia queda casi
// gratis: solo el objeto.
//
// ASCII puro. (o_-)
package team.visceral.organellium.worldgen.mixin.light;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.chunk.DataLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import team.visceral.organellium.worldgen.light.MapaDeLuzAcceso;

/**
 * [DELTA] MEMORIA (2026-12-10) `copy()` de bloque: sin clon del indice, mapa compartido. (o_-)
 */
@Mixin(targets = "net.minecraft.world.level.lighting.BlockLightSectionStorage$BlockDataLayerStorageMap")
public abstract class MapaDeLuzBloqueMixin {

    /** Igual que en cielo: `map` deja de usarse y su clon era el coste. (o_-) */
    @Redirect(method = "copy",
            at = @At(value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;"
                            + "clone()Lit/unimi/dsi/fastutil/longs/Long2ObjectOpenHashMap;"))
    private Long2ObjectOpenHashMap<DataLayer> organelliumSinClon(
            Long2ObjectOpenHashMap<DataLayer> original) {
        return new Long2ObjectOpenHashMap<>();
    }

    /** La copia comparte el mapa concurrente del original. (o_-) */
    @Inject(method = "copy", at = @At("RETURN"))
    private void organelliumComparte(CallbackInfoReturnable<Object> cir) {
        Object copia = cir.getReturnValue();
        ((MapaDeLuzAcceso) copia).organelliumMapa(((MapaDeLuzAcceso) this).organelliumMapa());
    }
}
