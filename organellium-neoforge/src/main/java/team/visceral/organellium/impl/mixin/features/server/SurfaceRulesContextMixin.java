// [DELTA] Organellium (2026-09-19) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import team.visceral.organellium.impl.server.SurfaceLazyBiomeSupplier;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * [DELTA] S1 SURFACE - {@code SurfaceRules$Context.updateY} sin allocation.
 *
 * <p>Diagnostico completo en {@link SurfaceLazyBiomeSupplier}. Resumen: vanilla asigna
 * 2 objetos por llamada (~66.000 por chunk) para un bioma que en la mayoria de las
 * llamadas nunca se consulta.</p>
 *
 * <p><b>PARIDAD - leer antes de tocar</b>: el cuerpo es copia fiel del vanilla salvo el
 * supplier. {@code lastUpdateY} se incrementa EXACTAMENTE igual (mismo orden, mismo
 * momento): NO es un contador vestigial, es el sello de invalidacion de cache de
 * {@code LazyYCondition.getContextLastUpdate()} (las condiciones stone_depth/water
 * computan una vez por nivel Y y reusan el resultado). Si se rompe, el terreno sale mal.</p>
 *
 * <p>El {@code pos} de vanilla NO se toca: solo lo usa {@code updateY} para el bioma y
 * {@code TemperatureHelperCondition} (linea 425), que lo setea explicito antes de usarlo.
 * Por eso este mixin usa su propio {@code MutableBlockPos} dentro del supplier.</p>
 *
 * <p><b>Kill switch REAL</b>: {@code -Dorganellium.surface.noAllocBiome=true} (default OFF).
 * El gate vive en {@code MixinPlugin.shouldApplyMixin}: con el flag OFF el mixin NO se
 * aplica, asi el baseline del A/B es vanilla puro y no una reimplementacion nuestra.</p>
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$Context")
public abstract class SurfaceRulesContextMixin {

    @Shadow
    long lastUpdateY;

    @Shadow
    int blockY;

    @Shadow
    int waterHeight;

    @Shadow
    int stoneDepthBelow;

    @Shadow
    int stoneDepthAbove;

    @Shadow
    Supplier<Holder<Biome>> biome;

    @Shadow
    @Final
    private Function<BlockPos, Holder<Biome>> biomeGetter;

    @Unique
    private SurfaceLazyBiomeSupplier organellium$lazyBiome;

    /**
     * @author Organellium
     * @reason Reemplaza el Suppliers.memoize(lambda) por bloque por un supplier reusado
     *         por Context. Semantica identica, cero allocations.
     */
    @Overwrite
    protected void updateY(int stoneDepthAbove, int stoneDepthBelow, int waterHeight, int x, int y, int z) {
        this.lastUpdateY++;
        this.blockY = y;
        this.waterHeight = waterHeight;
        this.stoneDepthBelow = stoneDepthBelow;
        this.stoneDepthAbove = stoneDepthAbove;

        SurfaceLazyBiomeSupplier lazy = this.organellium$lazyBiome;
        if (lazy == null) {
            lazy = new SurfaceLazyBiomeSupplier(this.biomeGetter);
            this.organellium$lazyBiome = lazy;
        }

        this.biome = lazy.at(x, y, z);
    }
}
