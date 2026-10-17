// [DELTA] Organellium (2026-10-18) - Module: neoforge
//
// VECTORIZACION DEL FILL DE DENSIDAD (el hot loop real del worldgen).
//
// QUE SE MIDIO (2026-10-18):
// - El `DISSECTION` SUESTIMA el pool: la fase NOISE es async (`fillFromNoise` devuelve un
//   future), asi que el RETURN de `ChunkStep.apply` mide solo el DISPATCH y el trabajo del
//   fill queda INVISIBLE en la tabla de hilos. La telemetria W3.10 si lo mide: **~70 ms de
//   CPU por chunk** => 841 chunks x 70ms = ~59 s de CPU = ~93% de la pared de 10.5 s.
//   El fill es lo que satura el pool de 6 hilos (el "53% ocupado" del DISSECTION es un
//   subconteo: solo ve las fases sincronicas).
// - 70ms x 0.86 (el "trilerp por bloque + aquifer + escrituras" del AGENTS) / 98.304 bloques
//   = **0.6 us por bloque**. Absurdo para un lerp3 + una escritura.
//
// EL HOT LOOP (extract, `NoiseChunk.fillAllDirectly`, el ContextProvider del CELL):
//   for (i = cellHeight-1; i >= 0; i--)      // 8
//     for (j = 0; j < cellWidth; j++)        // 4
//       for (k = 0; k < cellWidth; k++) {    // 4
//         inCellZ = k; array[arrayIndex++] = df.compute(this);
//       }
// = 128 `compute()` por cell por interpolador; 768 cells x 11 interpoladores = **1.08M
// llamadas por chunk**. Y `compute` es una llamada VIRTUAL a `Mth.lerp3` (7 lerps + 3
// divisiones), asi que el JIT NO puede hoistear nada entre iteraciones.
//
// LA ESTRUCTURA QUE SE EXPLOTA (y por que es BIT-EXACTO):
//   Mth.lerp3(fx, fy, fz, n000, n100, n010, n110, n001, n101, n011, n111)
//     = lerp(fz, A, B)
//   con  A = lerp(fy, lerp(fx, n000, n100), lerp(fx, n010, n110))
//        B = lerp(fy, lerp(fx, n001, n101), lerp(fx, n011, n111))
// **A y B dependen solo de fx y fy** => dentro del loop interno (k / fz) son CONSTANTES.
// Se hoistean (28 lerps por 4 valores -> 6) y las 4 iteraciones quedan en un `lerp` puro.
// Las fracciones se calculan con la MISMA expresion que vanilla (`(double)inCellZ /
// (double)cellWidth`) y `Mth.lerp` es `e + d*(f-e)` => mismo orden de operaciones =>
// **resultado bit-exacto** (verificado con `compare-parity.ps1`).
//
// Flag: `organellium.fill.vector` (default TRUE desde 2026-10-18) + senal [MixinGate].
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.fastnoise.OrganelliumNoiseFillDispatcher;

@Mixin(NoiseChunk.class)
public abstract class NoiseChunkVectorFillMixin {

    @Unique
    private static final boolean ORG_VEC =
            Boolean.parseBoolean(System.getProperty("organellium.fill.vector", "true"));

    @Shadow
    private int cellWidth;

    @Shadow
    private int cellHeight;

    @Shadow
    private int inCellX;

    @Shadow
    private int inCellY;

    @Shadow
    private int inCellZ;

    @Shadow
    private int arrayIndex;

    @Inject(method = "fillAllDirectly", at = @At("HEAD"), cancellable = true)
    private void organellium$vectorFill(double[] array, DensityFunction df, CallbackInfo ci) {
        if (!ORG_VEC) {
            return;
        }
        if (!(df instanceof NoiseChunk.NoiseInterpolator ni)) {
            return; // solo los interpoladores tienen la estructura lerp3 con esquinas constantes
        }
        final int cw = this.cellWidth;
        final int ch = this.cellHeight;
        final double n000 = ni.noise000;
        final double n100 = ni.noise100;
        final double n010 = ni.noise010;
        final double n110 = ni.noise110;
        final double n001 = ni.noise001;
        final double n101 = ni.noise101;
        final double n011 = ni.noise011;
        final double n111 = ni.noise111;
        int idx = 0;
        // Mismo orden que vanilla: y DESC, luego x, luego z (define el indice del array).
        for (int i = ch - 1; i >= 0; i--) {
            this.inCellY = i;
            final double fy = (double) i / (double) ch;
            for (int j = 0; j < cw; j++) {
                this.inCellX = j;
                final double fx = (double) j / (double) cw;
                // A y B NO dependen de fz => constantes en el loop interno.
                final double a = Mth.lerp(fy, Mth.lerp(fx, n000, n100), Mth.lerp(fx, n010, n110));
                final double b = Mth.lerp(fy, Mth.lerp(fx, n001, n101), Mth.lerp(fx, n011, n111));
                for (int k = 0; k < cw; k++) {
                    this.inCellZ = k;
                    array[idx++] = Mth.lerp((double) k / (double) cw, a, b);
                }
            }
        }
        this.arrayIndex = idx;
        // F1b.13: contador. Si queda en 0 con interp>0, este mixin NUNCA aplica (la raiz no es un
        // interpolador) => el flag `fill.vector` no acelera el camino que domina (o_O)
        OrganelliumNoiseFillDispatcher.noteVectorFill();
        ci.cancel();
    }
}
