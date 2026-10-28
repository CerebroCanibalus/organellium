// [DELTA] Organellium (2026-10-28) - Module: neoforge - POLISOMA: G3.1 primeHeightmaps repartido.
//
// POR QUE UN MIXIN PROPIO Y NO EL DE RIBOSOMA: `ribosome/mixin/MixinHeightmap` es la
// instrumentacion de Ribosoma y ADR-0023 deja Ribosoma como camino CPU INTACTO. Este mixin vive en
// su propio paquete y en su propio config (`polisoma.mixins.json`), apunta al MISMO metodo y
// CANCELA solo si el reparto corrio entero. Con la bandera OFF el HEAD sale en la primera linea y
// vanilla hace su camino byte a byte. (o_o)
//
// RELACION CON EL MIXIN DE RIBOSOMA: los dos son `@Inject` en HEAD de `primeHeightmaps`, y el orden
// entre injectors del mismo punto NO esta definido. No es un problema: la instrumentacion de
// Ribosoma solo cronometra y su RETURN no se ejecuta si este cancela, asi que el unico efecto es
// que con las DOS banderas encendidas las stats de `prime` no cuentan las llamadas repartidas. Se
// declara aqui para que nadie lo confunda con un bug de contadores. (x_x)
package team.visceral.organellium.polisoma.mixin;

import java.util.Set;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.polisoma.PolisomaHeightmap;
import team.visceral.organellium.polisoma.PolisomaSonda;

@Mixin(Heightmap.class)
public abstract class MixinPolisomaHeightmap {

    /**
     * Cancela SOLO si el camino repartido corrio entero. Si declina (accessor sin aplicar, sin
     * tipos, o el reparto fallo) NO se ha escrito nada y vanilla rehace el trabajo con normalidad:
     * escribir dos veces el mismo valor en un heightmap es inofensivo por construccion. (mu_mu)
     */
    @Inject(method = "primeHeightmaps", at = @At("HEAD"), cancellable = true)
    private static void polisoma$primeRepartido(ChunkAccess chunk, Set<Heightmap.Types> types,
            CallbackInfo ci) {
        if (!PolisomaHeightmap.enabled()) {
            return;
        }
        long nanos = PolisomaHeightmap.prime(chunk, types);
        if (nanos < 0L) {
            return;
        }
        // Sonda gateada: L5 dice que una sonda sin bandera contamina lo que mide, asi que se
        // consulta DESPUES de escribir y solo se anota la CUENTA (nada de cronometro: el tiempo de
        // un paso sin sistema completo no significa nada, ley L8). (o_-)
        if (PolisomaSonda.on()) {
            PolisomaSonda.heightmap();
        }
        ci.cancel();
    }
}