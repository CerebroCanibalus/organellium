// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.clima.OrganelliumRejillaClima;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuBiomas;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) ADR-0018 S2-M2: la puerta del kernel `biomasSeleccion`.
 *
 * <p>Paridad EXACTA kernel vs la replica CPU (que ya demostro ser `findValueBruteForce` letra a
 * letra en `BiomeGridParityTest`), sobre los MISMOS q cuantizados: mismo input -> mismo indice.
 * El q es sintetico y a proposito agresivo: uniforme ancho, min/max exactos de hojas (empates
 * por todas partes) y PUNTOS INTERIORES de cajas (donde el early-exit al fitness 0 es la
 * diferencia entre "primer contendiente" y "el ultimo que paso"). Esta capa NO toca densidades:
 * la fidelity de las 6 funciones via dfcl se mide en M3 (end-to-end contra el contenedor de
 * vanilla), no aqui. (mu_mu)
 */
class BiomasGpuParityTest {

    static {
        // La puerta del kernel exige el organo encendido; en el juego el default sigue OFF.
        System.setProperty("organellium.coral.biomas", "true");
    }

    private static Climate.ParameterList<ResourceKey<Biome>> overworld() {
        TestBootstrap.vanilla();
        return MultiNoiseBiomeSourceParameterList.knownPresets()
                .get(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD);
    }

    @Test
    void kernelIgualaAReplicaSobreLosMismosQ() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay kernel");
        assertTrue(OrganelliumGpuBiomas.preparar(OrganelliumGpuDevice.get()),
                "el kernel biomasSeleccion no compilo");

        var pl = overworld();
        var tabla = OrganelliumRejillaClima.desde(pl);
        var hojas = pl.values();
        var r = new Random(20261027L);

        final int n = 4096;
        int[] q6 = new int[n * 6];
        for (int i = 0; i < n; i++) {
            int modo = i % 4;
            var pp = hojas.get(r.nextInt(hojas.size())).getFirst();
            Climate.Parameter[] ps = {
                    pp.temperature(), pp.humidity(), pp.continentalness(),
                    pp.erosion(), pp.depth(), pp.weirdness()};
            for (int d = 0; d < 6; d++) {
                long v;
                if (modo == 0) {
                    v = r.nextInt(24000) - 12000;                  // ancho
                } else if (modo == 1) {
                    v = (r.nextBoolean() ? ps[d].min() : ps[d].max()); // canto exacto
                } else if (modo == 2) {
                    v = (ps[d].min() + ps[d].max()) / 2;            // interior (early-exit)
                } else {
                    long base = r.nextBoolean() ? ps[d].min() : ps[d].max();
                    v = base + r.nextInt(5) - 2;                    // ±2 del borde
                }
                q6[i * 6 + d] = (int) v;
            }
        }

        int[] esperado = new int[n];
        for (int i = 0; i < n; i++) {
            esperado[i] = tabla.mejorIndice(q6[i * 6], q6[i * 6 + 1], q6[i * 6 + 2],
                    q6[i * 6 + 3], q6[i * 6 + 4], q6[i * 6 + 5]);
        }

        long t0 = System.nanoTime();
        int[] delKernel = OrganelliumGpuBiomas.seleccionar(
                OrganelliumGpuDevice.get(), tabla, q6, n);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        assertNotNull(delKernel, "el kernel devolvio null (build/upload/enqueue)") ;
        assertEquals(n, delKernel.length);

        int difs = 0;
        for (int i = 0; i < n; i++) {
            if (esperado[i] != delKernel[i]) {
                if (difs < 3) {
                    System.out.printf("  DIFF@%d q=[%d,%d,%d,%d,%d,%d] esperado=%d kernel=%d%n",
                            i, q6[i * 6], q6[i * 6 + 1], q6[i * 6 + 2], q6[i * 6 + 3],
                            q6[i * 6 + 4], q6[i * 6 + 5], esperado[i], delKernel[i]);
                }
                difs++;
            }
        }
        System.out.printf("=== BiomasGpuParity | n=%d hojas=%d | %d ms | diffs=%d%n",
                n, tabla.hojas(), ms, difs);
        assertEquals(0, difs, "kernel y replica divergen (int64, upload o early-exot)") ;
    }
}
