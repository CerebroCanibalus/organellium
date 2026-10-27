// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.clima;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.clima.OrganelliumRejillaClima;

import java.util.Optional;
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
 *       publico para verificar su arbol. Ahi la paridad es EXACTA por construccion: 0 diffs,
 *       y cualquier diff es un bug NUESTRO (orden, cuantizador, metrica).</li>
 *   <li>{@code arbolDeVanillaSoloDifiereEnEmpates}: el arbol real de vanilla
 *       ({@code findValue}) contra la replica. Aqui las diferencias son LICITAS solo si son
 *       EMPATES (fitness identico): el arbol poda con `lastResult` y elige otro minimo igual.
 *       Un diff con fitness DISTINTO = el contrato esta roto (o la replica miente).</li>
 * </ol>
 *
 * <p>Criterio ADR-0018/L11: el motor consume SU rejilla (auto-consistencia); la desviacion
 * contra el arbol se REPORTA como diagnostico con su tasa. (mu_mu)
 */
class BiomeGridParityTest {

    private static Climate.ParameterList<Holder<Biome>> overworld() {
        TestBootstrap.vanilla();
        // Ruta 100 % publica: ctor de `MultiNoiseBiomeSourceParameterList` + un
        // HolderGetter<Biome> casero sobre el registro bootstrappeado. (conocidoPresets /
        // provider().apply() estan fuera: BY_NAME es package-private y el accessor del record
        // expone una interfaz package-private - ⊘ depender de que el decompile mienta.)
        var registro = BuiltInRegistries.BIOME;
        HolderGetter<Biome> getter = new HolderGetter<Biome>() {
            @Override
            public Optional<Holder.Reference<Biome>> get(ResourceKey<Biome> key) {
                return registro.getHolder(key);
            }
        };
        return new MultiNoiseBiomeSourceParameterList(
                MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD, getter).parameters();
    }

    /** fitness clonada de `Climate$ParameterPoint.fitness` via accessors publicos. */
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

    /**
     * Dos regimenes de target: uniforme ancho (cubre el espacio de clima) y ACORDE A
     * FRONTERAS (min/max de las hojas +/- 2: ahi es donde un error de cuantizacion o de
     * tie-break se nota).
     */
    private static long[][] targets(Climate.ParameterList<Holder<Biome>> pl, int n, long seed) {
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
        int primerDiff = -1;
        for (int i = 0; i < qs.length; i++) {
            Holder<Biome> esperado = pl.findValueBruteForce(tp(qs[i]));
            Holder<Biome> obtenido = tabla.valores.get(
                    tabla.mejorIndice(qs[i][0], qs[i][1], qs[i][2], qs[i][3], qs[i][4], qs[i][5]));
            if (esperado != obtenido) {
                difs++;
                if (primerDiff < 0) {
                    primerDiff = i;
                }
            }
        }
        System.out.printf("=== BiomeGridParity | hojas=%d | vs BRUTO vanilla: %d/%d diffs%n",
                tabla.hojas(), difs, qs.length);
        if (primerDiff >= 0) {
            System.out.printf("  primer diff@%d q=%s%n", primerDiff, java.util.Arrays.toString(qs[primerDiff]));
        }
        assertEquals(0, difs, "la replica NO iguala al oraculo bruto de vanilla (tie-break, "
                + "metrica u orden rotos)");
    }

    @Test
    void arbolDeVanillaSoloDifiereEnEmpates() {
        var pl = overworld();
        var tabla = OrganelliumRejillaClima.desde(pl);
        long[][] qs = targets(pl, 30_000, 90919091L);
        int diffs = 0;
        int noEmpates = 0;
        for (int i = 0; i < qs.length; i++) {
            var punto = tp(qs[i]);
            Holder<Biome> delArbol = pl.findValue(punto);
            Holder<Biome> deReplica = tabla.valores.get(
                    tabla.mejorIndice(qs[i][0], qs[i][1], qs[i][2], qs[i][3], qs[i][4], qs[i][5]));
            if (delArbol == deReplica) {
                continue;
            }
            diffs++;
            // las dos hojas candidatas: buscar SU ParameterPoint por identidad de payload
            long fArbol = -1;
            long fReplica = -1;
            for (var par : pl.values()) {
                if (par.getSecond() == delArbol) {
                    fArbol = Math.max(fArbol, fitness(par.getFirst(), qs[i]));
                }
                if (par.getSecond() == deReplica) {
                    long fr = fitness(par.getFirst(), qs[i]);
                    if (fReplica < 0 || fr < fReplica) {
                        fReplica = fr;
                    }
                }
            }
            if (fArbol != fReplica) {
                noEmpates++;
                System.out.printf("  DIFF NO-EMPATE@%d: q=%s fitnessArbol=%d fitnessReplica=%d%n",
                        i, java.util.Arrays.toString(qs[i]), fArbol, fReplica);
            }
        }
        System.out.printf("=== BiomeGridParity | vs ARBOL vanilla: %d/%d diffs (%d no-empate)%n",
                diffs, qs.length, noEmpates);
        assertEquals(0, noEmpates, "hay diffs con fitness DISTINTO: o el contrato del arbol "
                + "no es 'min fitness' o la replica mide otra cosa");
        assertTrue(diffs * 1000L / qs.length <= 50L,
                "la tasa de empates contra el arbol debe ser marginal (<5 %); diffs=" + diffs);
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
