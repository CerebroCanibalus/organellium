// [DELTA] Organellium (2026-10-18) - Module: worldgen/fastnoise
//
// ACUIFERO: SALIDA TEMPRANA "HIGH AIR" (gate `organellium.aquifer.highair`, default FALSE).
//
// ORIGEN: C2ME (RelativityMC / ishland) via el port Forge `FastChunkGen` (Misanthropy), ambos MIT.
// Metodo original: `MixinAquiferSamplerImpl.computeSubstance` (C2ME "optimizeAquifer").
// Ver docs/plans/post-noche-memoria.md F1b.15 para la comparacion y la atribucion.
//
// QUE MIDE ESTE ATAQUE (numeros nuestros, sesion 2026-10-18): el acuifero es **29,2% del fill**
// con **99.099 llamadas por chunk = UNA POR BLOQUE**, y **69% de esas llamadas entran al cuerpo
// caro** (densidad <= 0 => el triple loop 2x3x2 de 12 iteraciones + la insercion de los 3 mas
// cercanos + hasta 3 `calculatePressure`). El 69% es coherente con un chunk de 384 de alto cuyo
// terreno llega a ~100: la mayor parte del chunk esta POR ENCIMA del acuifero.
//
// POR QUE ES BIT-EXACTO (verificado en el extract, no asumido):
//   `Aquifer.FluidStatus.at(y)` = `y < fluidLevel ? fluidType : AIR`. O sea: por encima del nivel
//   de fluido el status YA devuelve AIRE. Si TODOS los 12 candidatos tienen su nivel por debajo del
//   bloque, vanilla termina devolviendo el `at(j)` del mas cercano = AIRE, con las presiones
//   negativas y el flag = `similarity(d1, d2) >= FLOWING_UPDATE_SIMULARITY`. Este atajo devuelve
//   exactamente eso: AIRE + el mismo flag calculado con las dos distancias mas cercanas.
//   => mismo blockstate, mismo `shouldScheduleFluidUpdate`. No hay cambio de terreno.
//
// POR QUE `@Inject` Y NO `@Overwrite`: el resto del metodo queda 100% vanilla (incluido el caso
// LAVA y el camino de presiones). Solo se corta el caso demostrado equivalente (^o^)
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Arrays;

@Mixin(Aquifer.NoiseBasedAquifer.class)
public abstract class AquiferHighAirMixin implements team.visceral.organellium.worldgen.cellbounds.IHighAir {

    @Unique
    private static final boolean ORGANELLIUM$ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.aquifer.highair", "false"));

    @Shadow @Final private Aquifer.FluidPicker globalFluidPicker;
    @Shadow @Final private PositionalRandomFactory positionalRandomFactory;
    @Shadow @Final private long[] aquiferLocationCache;
    @Shadow @Final private int minGridX;
    @Shadow @Final private int minGridY;
    @Shadow @Final private int minGridZ;
    @Shadow @Final private int gridSizeX;
    @Shadow @Final private int gridSizeZ;
    @Shadow protected boolean shouldScheduleFluidUpdate;

    @Shadow
    private Aquifer.FluidStatus getAquiferStatus(long packedPos) {
        throw new AssertionError();
    }

    /** La misma funcion que vanilla: `1 - |b-a| / 25` sobre distancias AL CUADRADO. */
    @Shadow
    protected static double similarity(int a, int b) {
        throw new AssertionError();
    }

    /** Nivel de fluido maximo de la celda gruesa (12 vecinos). Cache por celda, como C2ME. */
    @Unique
    private int[] organellium$maxFluidLevels;

    /** `similarity(nearest, second)` de la ultima llamada a {@link #organellium$computeNearestSim}. */
    @Unique
    private double organellium$nearestSim;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$initCache(CallbackInfo ci) {
        this.organellium$maxFluidLevels = new int[this.aquiferLocationCache.length];
        Arrays.fill(this.organellium$maxFluidLevels, Integer.MIN_VALUE);
    }

    @Inject(method = "computeSubstance", at = @At("HEAD"), cancellable = true)
    private void organellium$highAir(DensityFunction.FunctionContext ctx, double density,
                                     CallbackInfoReturnable<BlockState> cir) {
        if (!ORGANELLIUM$ENABLED || density > 0.0) {
            return; // densidad > 0 => vanilla devuelve null (defaultBlock). No se toca.
        }
        final int x = ctx.blockX();
        final int y = ctx.blockY();
        final int z = ctx.blockZ();
        final Aquifer.FluidStatus fs = this.globalFluidPicker.computeFluid(x, y, z);
        if (fs.at(y).is(Blocks.LAVA)) {
            return; // caso lava: camino vanilla intacto.
        }
        final int l = Math.floorDiv(x - 5, 16);
        final int m = Math.floorDiv(y + 1, 12);
        final int n = Math.floorDiv(z - 5, 16);
        if (y - 5 < fs.fluidLevel || y - 5 < this.organellium$maxFluidLevel(l, m, n)) {
            return;
        }
        if (!this.organellium$computeNearestSim(x, y, z, l, m, n)) {
            return;
        }
        // [v2 - CORRECCION 2026-10-18] vanilla solo devuelve AIRE en SU rama `d1 <= 0.0`. Con `d1 > 0.0`
        // entra a la cadena de presiones (`calculatePressure`), que con fluidLevel distintos devuelve
        // una presion POSITIVA => `density + d2 > 0` => `return null` (= PIEDRA). La condicion de
        // arriba habla de NIVELES DE FLUIDO y `d1` habla de DISTANCIAS: son independientes, asi que
        // `d1 > 0` es alcanzable. Sin esta guarda el atajo devolvia AIRE donde vanilla devuelve
        // PIEDRA => terreno distinto (F1b.24). Con la guarda se entra SOLO a la rama exacta de vanilla
        // => equivalencia por construccion, no por casualidad.
        if (this.organellium$nearestSim > 0.0) {
            return;
        }
        this.shouldScheduleFluidUpdate =
                this.organellium$nearestSim >= similarity(Mth.square(10), Mth.square(12));
        cir.setReturnValue(Blocks.AIR.defaultBlockState());
    }

    /** Posicion aleatoria de la celda gruesa (misma que vanilla, con su cache y su sentinel). */
    @Unique
    private long organellium$location(int gx, int gy, int gz) {
        final int index = ((gy - this.minGridY) * this.gridSizeZ + gz - this.minGridZ) * this.gridSizeX
                + gx - this.minGridX;
        long location = this.aquiferLocationCache[index];
        if (location == Long.MAX_VALUE) {
            final RandomSource random = this.positionalRandomFactory.at(gx, gy, gz);
            location = BlockPos.asLong(gx * 16 + random.nextInt(10), gy * 12 + random.nextInt(9),
                    gz * 16 + random.nextInt(10));
            this.aquiferLocationCache[index] = location;
        }
        return location;
    }

    /** Nivel de fluido maximo entre los 12 vecinos de la celda. Se calcula UNA vez por celda. */
    @Unique
    private int organellium$maxFluidLevel(int l, int m, int n) {
        final int index = ((m - this.minGridY) * this.gridSizeZ + n - this.minGridZ) * this.gridSizeX
                + l - this.minGridX;
        int max = this.organellium$maxFluidLevels[index];
        if (max == Integer.MIN_VALUE) {
            for (int u = 0; u <= 1; u++) {
                for (int v = -1; v <= 1; v++) {
                    for (int w = 0; w <= 1; w++) {
                        max = Math.max(max,
                                this.getAquiferStatus(this.organellium$location(l + u, m + v, n + w)).fluidLevel);
                    }
                }
            }
            this.organellium$maxFluidLevels[index] = max;
        }
        return max;
    }

    /**
     * `d1` de vanilla: la similitud de las DOS distancias mas cercanas de las 12 (no hacen falta las
     * tres). Deja el valor en {@link #organellium$nearestSim} y devuelve false si no se pudo calcular.
     *
     * <p>La seleccion es la MISMA de vanilla (comparaciones `>=`: los empates se los queda el ultimo
     * visto) => `nearest` = `k1`, `second` = `l1`.
     */
    @Unique
    private boolean organellium$computeNearestSim(int x, int y, int z, int l, int m, int n) {
        int nearest = Integer.MAX_VALUE;
        int second = Integer.MAX_VALUE;
        for (int u = 0; u <= 1; u++) {
            for (int v = -1; v <= 1; v++) {
                for (int w = 0; w <= 1; w++) {
                    final long packed = this.organellium$location(l + u, m + v, n + w);
                    final int dx = BlockPos.getX(packed) - x;
                    final int dy = BlockPos.getY(packed) - y;
                    final int dz = BlockPos.getZ(packed) - z;
                    final int dist = dx * dx + dy * dy + dz * dz;
                    if (nearest >= dist) {
                        second = nearest;
                        nearest = dist;
                    } else if (second >= dist) {
                        second = dist;
                    }
                }
            }
        }
        if (second == Integer.MAX_VALUE) {
            return false;
        }
        this.organellium$nearestSim = similarity(nearest, second);
        return true;
    }

    /**
     * El flag que vanilla deja en su rama "todo por encima" (`d1 >= FLOWING_UPDATE_SIMULARITY`).
     * Reusa el `d1` ya calculado por {@link #organellium$computeNearestSim}.
     */
    @Unique
    private boolean organellium$highAirFluidUpdate(int x, int y, int z, int l, int m, int n) {
        if (!this.organellium$computeNearestSim(x, y, z, l, m, n)) {
            return false;
        }
        return this.organellium$nearestSim >= similarity(Mth.square(10), Mth.square(12));
    }

    // =========================================================================
    // CONTRATO IHighAir (lo que el salteo de celdas necesita)
    // =========================================================================

    /**
     * true si TODA la caja esta por encima de todos los niveles de fluido relevantes.
     * MISMA condicion que el atajo por bloque (`y - 5 >= globalFluidPicker.fluidLevel` y
     * `y - 5 >= maxFluidLevel`), aplicada a la caja entera. El nivel de fluido maximo sale del mismo
     * cache por celda gruesa, asi que el costo es una consulta por celda de 12, no por bloque.
     */
    @Override
    public boolean organellium$allHighAir(int minX, int minY, int minZ, int sizeXZ, int sizeY) {
        for (int y = minY; y < minY + sizeY; y++) {
            final int m = Math.floorDiv(y + 1, 12);
            for (int x = minX; x < minX + sizeXZ; x++) {
                final int l = Math.floorDiv(x - 5, 16);
                for (int z = minZ; z < minZ + sizeXZ; z++) {
                    if (y - 5 < this.globalFluidPicker.computeFluid(x, y, z).fluidLevel
                            || y - 5 < this.organellium$maxFluidLevel(l, m, Math.floorDiv(z - 5, 16))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * Replica el flag de vanilla en el ULTIMO bloque de la celda salteada. Si la celda era SOLIDA el
     * flag va false; si no, se calcula como lo haria vanilla en ese bloque.
     */
    @Override
    public void organellium$skippedCell(boolean solid, int lastX, int lastY, int lastZ) {
        this.shouldScheduleFluidUpdate = !solid && this.organellium$highAirFluidUpdate(lastX, lastY, lastZ,
                Math.floorDiv(lastX - 5, 16), Math.floorDiv(lastY + 1, 12), Math.floorDiv(lastZ - 5, 16));
    }
}
