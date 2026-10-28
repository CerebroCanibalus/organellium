// [DELTA] Organellium (2026-10-28) - Module: neoforge - G3.1: accessor de `Heightmap.setHeight`.
//
// POR QUE UN ACCESSOR Y NO UN AT: `setHeight` es `private` en `Heightmap` y el AT esta PROHIBIDO
// para esta tanda (regla del encargo). La jerarquia de la casa (AT > evento > mixin > reflexion)
// deja este escalon en el mixin, y ademas es un CONTRATO PURO: solo agrega un invocador, no
// cambia ni una rama del original. Por eso va SIEMPRE aplicado (sin flag), igual que los
// accessors de `CacheAllInCell`/`CacheOnce` de la casa: gatear un contrato por consumidor se
// rompe en cuanto aparece un consumidor nuevo. (o_o)
//
// FIRMA EXACTA (verificada en el extract, `Heightmap.java` L115):
//   private void setHeight(int p_64246_, int p_64247_, int p_64248_)   // (x, z, y)
// y el valor que guarda es `y - chunk.getMinBuildHeight()`. (x_x)
package team.visceral.organellium.polisoma.mixin;

import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Heightmap.class)
public interface IHeightmapWriter {

    /** Escribe la altura (en coordenadas de mundo, no offset) de la columna (x,z). (^o^) */
    @Invoker("setHeight")
    void organellium$setHeight(int x, int z, int y);
}
