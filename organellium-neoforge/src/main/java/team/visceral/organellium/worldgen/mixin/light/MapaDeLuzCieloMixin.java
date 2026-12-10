// [DELTA] MEMORIA (2026-12-10) - Module: neoforge
//
// LA COPIA DEL MAPA DE CIELO DEJA DE CLONAR EL INDICE.
//
// `SkyDataLayerStorageMap.copy()` hacia `new SkyDataLayerStorageMap(map.clone(), topSections.clone(),
// currentLowestY)` y ese `map.clone()` era el 4,5 GB/min medido. Aqui:
//   1. se redirige el clon del mapa de capas a un mapa VACIO (el `map` de vanilla deja de usarse: la
//      verdad es el `MapaGuia` del padre),
//   2. al volver de `copy()` se le comparte al resultado el MISMO `MapaGuia` que tiene el original.
// `topSections` y `currentLowestY` se siguen copiando como siempre: son pocos (columnas) y asi el
// lector conserva la foto por lote que vanilla le promete para esas dos estructuras.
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
 * [DELTA] MEMORIA (2026-12-10) `copy()` de cielo: sin clon del indice, mapa compartido. (o_-)
 */
@Mixin(targets = "net.minecraft.world.level.lighting.SkyLightSectionStorage$SkyDataLayerStorageMap")
public abstract class MapaDeLuzCieloMixin {

    /**
     * El clon del indice se sustituye por un mapa vacio: nadie lee `map` (todas las lecturas van por
     * `MapaGuia`), y clonarlo era justo el coste. (o_-)
     */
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
