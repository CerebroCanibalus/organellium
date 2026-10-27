// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// BUSQUEDA POR IDENTIDAD EN EL MAPA `wrapped` DEL NoiseChunk.
//
// EL COSTO QUE ELIMINA (medido en el extract, no supuesto):
//     private final Map<DensityFunction, DensityFunction> wrapped = new HashMap<>();   // L35
//     return this.wrapped.computeIfAbsent(p_209214_, this::wrapNew);                   // L351
// `HashMap.computeIfAbsent` hace DOS cosas O(subarbol) POR LOOKUP:
//   1. `hashCode()` de la clave -- el hashCode de un record de densidad RECURSA sus hijos.
//   2. `equals()` contra los candidatos del bucket -- tambien recursa.
// Y `mapAll` se llama ~8 veces por chunk (extract: L139 el router ⊕ L152 `finalDensity` OTRA vez
// ⊕ L164-169 los 6 nodos de clima), cada una recorriendo el arbol => el total es **O(N^2)**.
//
// POR QUE NO UN CACHE DE hashCode (lo que hacia `DensityFunctionHashCacheMixin`, RETIRADO):
// cachear el hash arregla el punto 1 y deja el 2 intacto, y cuesta un `@Unique int` por nodo
// (memoria por instancia, y el arbol se reconstruye por chunk) mas 15 mixins (uno por tipo de
// record). Arregla la mitad del problema pagando el doble de superficie.
//
// QUE HACE ESTE: el mapa busca por IDENTIDAD (`System.identityHashCode` ⊕ `==`), ambos O(1).
// No hay hash que calcular ni subarbol que comparar. UN mixin, UN punto de inyeccion, CERO campos
// nuevos.
//
// POR QUE ES CORRECTO (y de que depende): la deduplicacion por identidad solo es equivalente a la
// estructural si el MISMO nodo logico es el MISMO objeto en cada recorrido. Eso es exactamente lo
// que garantiza `DensityFunctionIdentityMixins` (`mapAll` devuelve `this` cuando los hijos no
// cambiaron) => **este mixin y los 16 de identidad son UN mecanismo y van con EL MISMO FLAG**.
// Con la identidad apagada, el mapa por identidad crearia envoltorios duplicados: correcto (mismos
// valores, todo determinista) pero con trabajo de mas. De ahi que compartan el kill-switch.
//
// QUE NO SE TOCA: el mapa `wrapped` de `RandomState` (2 campos). Se consulta UNA vez por MUNDO, no
// por chunk => su O(N^2) es despreciable y no justifica un mixin.
//
// Flag: `?organellium.df.identity` (default TRUE; `-Dorganellium.df.identity=false` lo apaga).
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Function;

@Mixin(NoiseChunk.class)
public abstract class NoiseChunkIdentityMapMixin {

    /**
     * Mapa propio por instancia. LANDMINE: NO se puede reemplazar el campo `wrapped` (es
     * `private final` con inicializador, y el anti-patron del proyecto prohibe `@Shadow @Mutable`
     * sobre ese caso). Tampoco alcanza con devolver un `IdentityHashMap` desde un `@Redirect` sobre
     * el `NEW java/util/HashMap`: el verificador exige que el reemplazo sea asignable al tipo
     * original, y `IdentityHashMap` NO extiende `HashMap`. Por eso se intercepta el LOOKUP, no el
     * campo. (o^_^o)
     */
    @Unique
    private final Map<DensityFunction, DensityFunction> organellium$identityWrapped = new IdentityHashMap<>();

    @Redirect(method = "wrap",
            at = @At(value = "INVOKE",
                    target = "Ljava/util/Map;computeIfAbsent("
                            + "Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;"))
    private Object organellium$identityComputeIfAbsent(Map<DensityFunction, DensityFunction> original,
                                                       Object key, Function<DensityFunction, DensityFunction> mapper) {
        return this.organellium$identityWrapped.computeIfAbsent((DensityFunction) key, mapper);
    }
}
