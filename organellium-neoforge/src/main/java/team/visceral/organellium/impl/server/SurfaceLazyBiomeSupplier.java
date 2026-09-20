// [DELTA] Organellium (2026-09-19) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * [DELTA] S1 SURFACE - reemplazo SIN allocation del {@code Suppliers.memoize(lambda)}
 * que vanilla crea en CADA {@code SurfaceRules.Context.updateY}.
 *
 * <p><b>El problema</b>: {@code updateY} se invoca una vez por bloque solido de la
 * columna (~130) en las 256 columnas del chunk -> ~33.000 llamadas por chunk. Vanilla
 * asigna 2 objetos por llamada (el lambda que captura {@code this} + el wrapper de
 * Guava) = <b>~66.000 allocations por chunk</b>. Y la mayoria NUNCA se lee: solo las
 * condiciones de bioma ({@code BiomeCondition} linea 186, {@code TemperatureHelperCondition}
 * linea 425) llaman a {@code get()}, y estan detras de {@code abovePreliminarySurface};
 * casi todo el rango bajo la superficie es basura pura.</p>
 *
 * <p><b>Contrato (identico a {@code Suppliers.memoize})</b>: el primer {@code get()} tras
 * un {@link #at(int, int, int)} computa y cachea; los siguientes devuelven el cacheado.
 * Vanilla crea un memoize NUEVO por {@code updateY}, o sea que la vida util del cache
 * vanilla es exactamente un intervalo {@code updateY} -> invalidar en {@code at()}
 * reproduce la semantica bit a bit. Se usa un flag {@code resolved} (y NO un chequeo de
 * null) para preservar el caso "el getter devuelve null", que Guava tambien cachea.</p>
 *
 * <p><b>Uso</b>: una instancia por {@code Context}, reusada en cada {@code updateY}.
 * Cero allocations en el camino caliente.</p>
 */
public final class SurfaceLazyBiomeSupplier implements Supplier<Holder<Biome>> {

    private final Function<BlockPos, Holder<Biome>> getter;
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    private int x;
    private int y;
    private int z;
    private boolean resolved;
    private Holder<Biome> value;

    public SurfaceLazyBiomeSupplier(Function<BlockPos, Holder<Biome>> getter) {
        this.getter = getter;
    }

    /**
     * Fija la posicion del bloque e INVALIDA el cache. Devuelve {@code this} para
     * encadenar en una sola linea desde el mixin.
     */
    public SurfaceLazyBiomeSupplier at(int x, int y, int z) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.resolved = false;
        this.value = null;
        return this;
    }

    @Override
    public Holder<Biome> get() {
        if (!this.resolved) {
            this.value = this.getter.apply(this.pos.set(this.x, this.y, this.z));
            this.resolved = true;
        }
        return this.value;
    }
}
