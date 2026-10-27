// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.clima;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.clima.OrganelliumRejillaClima;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) ADR-0018 S2-M1: la puerta de la seleccion de bioma.
 *
 * <p>DOS brazos, dos verdades:
 * <ol>
 *   <li>{@code replicaIgualaAlOraculoBrutoDeVanilla}: la replica (scan primer-minimo en orden
 *       de insercion) contra {@code findValueBruteForce} - el ORACULO que el propio vanilla
 *       publico para verificar su arbol. Ahi la paridad es EXACTA por construccion: 0 diffs.</li>
 *   <li>{@code arbolDeVanillaSoloDifiereEnEmpates}: el arbol real de vanilla ({@code findValue})
 *       contra la replica. Las diferencias aqui solo son LICITAS si son EMPATES (fitness
 *       identico). Un diff con fitness DISTINTO = contrato roto (o replica que miente).</li>
 *   <li>{@code cuantizadorIgualaAlDeVanilla}: el (long)(float*10000) clonado, 200k muestras.</li>
 * </ol>
 *
 * <p>Payload {@code ResourceKey<Biome>} (via {@code knownPresets()}, publica): evita el
 * {@code HolderGetter}, cuyo abstract movio NeoForge a {@code TagKey}, y la construccion del
 * Holder de bioma (registro datapack). La identidad del ResourceKey es estable entre hojas
 * (los Biomes.* son estaticos), que es lo que necesita la paridad por {@code ==}. (mu_mu)
 */
class BiomeGridParityTest {

    /** ParameterList del overworld por la via publica: preset -> ResourceKey como payload. */
    private static Climate.ParameterList<ResourceKey<Biome>> overworld() {
        TestBootstrap.vanilla();
        return MultiNoiseBiomeSourceParameterList.knownPresets()
                .get(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD);
    }

    /** fitness clonada de {@code Climate$ParameterPoint.fitness} via accessors publicos. */
    private static long fitness(Climate.ParameterPoint pp, long[] q) {
        Climate.Parameter[] ps = {
                pp.temperature(), pp.humidity(), pp.continentalness(),
                pp.erosion(), pp.depth(), pp.weirdness()};
        long f = pp.offset() * pp.offset();
        for (int k = 0; k < 6; k++) {
            long d = ps[k].distance(q[k]);
            f += d * d;
        }
        return f;
    }

    /** Uniforme ancho (espacio de clima) + ACORDE A FRONTERAS (min/max de hojas +/- 2). */
    private static long[][] targets(Climate.ParameterList<ResourceKey<Biome>> pl, int n, long seed) {
        var r = new Random(seed);
        var hojas = pl.values();
        long[][] out = new long[n][6];
        for (int i = 0; i < n; i++) {
            if (r.nextBoolean()) {
                for (int k = 0; k < 6; k++) {
                    out[i][k] = r.nextInt(24000) - 12000;
                }
            } else {
                var pp = hojas.get(r.nextInt(hojas.size())).getFirst();
                Climate.Parameter[] ps = {
                        pp.temperature(), pp.humidity(), pp.continentalness(),
                        pp.erosion(), pp.depth(), pp.weirdness()};
                for (int k = 0; k < 6; k++) {
                    long base = r.nextBoolean() ? ps[k].min() : ps[k].max();
                    out[i][k] = base + r.nextInt(5) - 2;
                }
            }
        }
        return out;
    }

    private static Climate.TargetPoint tp(long[] q) {
        return new Climate.TargetPoint(q[0], q[1], q[2], q[3], q[4], q[5]);
    }

    @Test
    void replicaIgualaAlOraculoBrutoDeVanilla() {
        var pl = overworld();
        var tabla = OrganelliumRejillaClima.desde(pl);
        long[][] qs = targets(pl, 30_000, 20261026L);
        int difs = 0;
        for (int i = 0; i < qs.length; i++) {
            ResourceKey<Biome> esperado = pl.findValueBruteForce(tp(qs[i]));
            ResourceKey<Biome> obtenido = tabla.valores.get(
                    tabla.mejorIndice(qs[i][0], qs[i][1], qs[i][2], qs[i][3], qs[i][4], qs[i][5]));
            if (esperado != obtenido) {
                difs++;
            }
        }
        System.out.printf("=== BiomeGridParity | hojas=%d | vs BRUTO vanilla: %d/%d diffs%n",
                tabla.hojas(), difs, qs.length);
        assertEquals(0, difs, "la replica NO iguala al oraculo bruto (tie-break/metrica/orden)");
    }

    @Test
    void arbolDeVanillaSoloDifiereEnEmpates() {
        var pl = overworld();
        var tabla = OrganelliumRejillaClima.desde(pl);
        long[][] qs = targets(pl, 30_000, 90919091L);
        int diffs = 0;
        int noOptimos = 0;
        for (int i = 0; i < qs.length; i++) {
            var punto = tp(qs[i]);
            ResourceKey<Biome> delArbol = pl.findValue(punto);
            int hojaReplica = tabla.mejorIndice(qs[i][0], qs[i][1], qs[i][2], qs[i][3], qs[i][4],
                    qs[i][5]);
            if (delArbol == tabla.valores.get(hojaReplica)) {
                continue;
            }
            diffs++;
            // M = el minimo REAL (la replica ya demostro darlo exacto contra el oraculo bruto).
            // Un diff es LICITO solo si el arbol tambien eligio una hoja optima (empate):
            // min fitness entre TODAS las hojas con el payload del arbol == m.
            long m = tabla.fitness(hojaReplica, qs[i]);
            long mejorPayloadArbol = Long.MAX_VALUE;
            for (var par : pl.values()) {
                if (par.getSecond() == delArbol) {
                    mejorPayloadArbol = Math.min(mejorPayloadArbol, fitness(par.getFirst(), qs[i]));
                }
            }
            if (mejorPayloadArbol != m) {
                noOptimos++;
                System.out.printf("  NO-OPTIMO@%d: q=%s fitnessArbol=%d fitnessMin=%d%n",
                        i, java.util.Arrays.toString(qs[i]), mejorPayloadArbol, m);
            }
        }
        System.out.printf("=== BiomeGridParity | vs ARBOL vanilla: %d/%d diffs (%d no-optimos)%n",
                diffs, qs.length, noOptimos);
        assertEquals(0, noOptimos, "el arbol eligio estrictamente peor que el minimo: o el "
                + "contrato no es min-fitness o la metrica de la replica mide otra cosa");
        assertTrue(diffs * 1000L / qs.length <= 150L,
                "empates del arbol deben ser <15 % (con ~7.500 hojas superpuestas abundan y ES "
                        + "lo que se mide; la replica fija el suyo por orden de insercion): diffs="
                        + diffs);
    }

    /** El cuantizador clonado: los float del spline entran por aqui y salen como vanilla. */
    @Test
    void cuantizadorIgualaAlDeVanilla() {
        var r = new Random(7L);
        for (int i = 0; i < 200_000; i++) {
            float v = (r.nextFloat() * 2.4f) - 1.2f;
            assertEquals(Climate.quantizeCoord(v), OrganelliumRejillaClima.cuantizar(v),
                    "divergencia del cuantizador en " + v);
        }
    }
}
