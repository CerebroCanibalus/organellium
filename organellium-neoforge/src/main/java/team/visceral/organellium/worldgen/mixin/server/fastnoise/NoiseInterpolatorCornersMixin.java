// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// IMPLEMENTA `INoiseInterpolator` para que `CellBounds` (clase pura, sin mixin) pueda leer las
// esquinas del interpolador.
//
// POR QUE `@Shadow` Y NO AT: `slice0`/`slice1` son PACKAGE-PRIVATE (extract, NoiseChunk.java:663/664).
// El mixin framework concede el acceso; un AT ademas seria ruido. Ver el landmine del proyecto:
// un mixin que no este en el mapa de `MixinPlugin` se DESACTIVA EN SILENCIO, asi que este va con su
// `Map.entry(...)` y su flag.
//
// GENERICO Y BARATO: dos getters que devuelven la referencia, sin copia. No cambia nada del juego
// mientras el flag este apagado (el mixin no se aplica).
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import team.visceral.organellium.worldgen.cellbounds.INoiseInterpolator;

@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$NoiseInterpolator")
public abstract class NoiseInterpolatorCornersMixin implements INoiseInterpolator {

    @Shadow
    private double[][] slice0;

    @Shadow
    private double[][] slice1;

    @Override
    public double[][] organellium$slice0() {
        return this.slice0;
    }

    @Override
    public double[][] organellium$slice1() {
        return this.slice1;
    }
}
