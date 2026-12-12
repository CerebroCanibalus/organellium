// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LA TABLA DE VECINOS SE GUARDA PLANA (ver `VecinosCompactos`).
//
// Se engancha al FINAL de `populateNeighbours`: vanilla ya construyo su `ArrayTable` y aqui se
// sustituye por el array plano con la MISMA relacion. `setValue`/`trySetValue`/`cycle` no cambian:
// siguen llamando `neighbours.get(propiedad, valor)`.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.mixin.memoria;

import java.util.Map;

import com.google.common.collect.ArrayTable;
import com.google.common.collect.Table;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import net.minecraft.world.level.block.state.StateHolder;
import net.minecraft.world.level.block.state.properties.Property;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.memoria.VecinosCompactos;

@Mixin(StateHolder.class)
public abstract class VecinosMemoriaMixin {

    /** Kill-switch: -Dorganellium.memoria.vecinos.compactos=false deja el `ArrayTable` de vanilla. (o_-) */
    @Unique
    private static final boolean ORGANELLIUM_VECINOS_COMPACTOS = Boolean.parseBoolean(
            System.getProperty("organellium.memoria.vecinos.compactos", "true"));

    @Shadow private Table<Property<?>, Comparable<?>, Object> neighbours;
    @Shadow private Reference2ObjectArrayMap<Property<?>, Comparable<?>> values;

    @Inject(method = "populateNeighbours", at = @At("RETURN"))
    private void organellium$compactar(Map<?, ?> estados, CallbackInfo ci) {
        if (!ORGANELLIUM_VECINOS_COMPACTOS
                || this.neighbours == null
                || this.neighbours.isEmpty()
                || !(this.neighbours instanceof ArrayTable)) {
            return;
        }
        this.neighbours = VecinosCompactos.de(this.neighbours, this.values.keySet());
    }
}
