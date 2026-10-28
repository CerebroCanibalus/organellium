// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge/tests
//
// E2 - GATE DE PARIDAD, TRES COMPARACIONES QUE NO SE TOCAN ENTRE SI:
//   1. `EstructurasLcg` vs `RandomSpreadStructurePlacement.getPotentialStructureChunk` (posicion)
//   2. `EstructurasLcg` vs `StructurePlacement.applyAdditionalChunkRestrictions`       (frecuencia)
//   3. kernel OpenCL    vs `EstructurasLcg` sobre una celda con halo                   (transporte)
//
// Por que 1 y 2 usan las clases de VANILLA y no una copia mia: si el oraculo y el
// implementado son el mismo codigo, el test no prueba nada. Aqui el juez es vanilla.
// Es aritmetica entera: `difs != 0` es un bug, no una tolerancia. (mu_mu)
package team.visceral.organellium.worldgen.estructuras;

import net.minecraft.core.Vec3i;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EstructurasLcgParityTest {

    /**
     * Las clases de vanilla que hacen de juez (`RandomSpreadStructurePlacement`) tienen
     * `CODEC` estatico sobre `BuiltInRegistries`: sin `Bootstrap.bootStrap()` su `<clinit>`
     * revienta con `ExceptionInInitializerError` y el test no mide nada. (x_x)
     */
    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** (spacing, separation, tipo 0=LINEAR 1=TRIANGULAR, salt) con los valores del data pack. */
    private static final int[][] COLOCACIONES = {
            {34, 8, 0, 10387312},   // village
            {32, 8, 0, 14357617},   // desert_pyramid
            {32, 8, 0, 14357618},   // jungle_temple
            {27, 4, 1, 165745296},  // ancient_city (triangular)
            {1, 0, 0, 7},           // degenerado: spacing 1
    };

    private static final long[] SEMILLAS = {0L, 1L, -1L, 4242424L, Long.MAX_VALUE / 7919L};

    private static RandomSpreadStructurePlacement colocacion(int[] c) {
        return new RandomSpreadStructurePlacement(c[0], c[1],
                c[2] == 0 ? RandomSpreadType.LINEAR : RandomSpreadType.TRIANGULAR, c[3]);
    }

    /** Compara la POSICION (no el booleano) contra vanilla, en un barrido grande. (^o^) */
    @Test
    void posicionCoincideConVanilla() {
        long difs = 0;
        long n = 0;
        for (int[] c : COLOCACIONES) {
            RandomSpreadStructurePlacement vanilla = colocacion(c);
            boolean lineal = c[2] == 0;
            for (long semilla : SEMILLAS) {
                for (int cx = -96; cx <= 96; cx += 3) {
                    for (int cz = -96; cz <= 96; cz += 3) {
                        ChunkPos esperado = vanilla.getPotentialStructureChunk(semilla, cx, cz);
                        long mio = EstructurasLcg.potencialStructureChunk(semilla, cx, cz,
                                c[0], c[1], lineal, c[3]);
                        int mx = (int) (mio >> 32);
                        int mz = (int) mio;
                        if (mx != esperado.x || mz != esperado.z) {
                            difs++;
                        }
                        n++;
                    }
                }
            }
        }
        System.out.println("[estructuras] posicion difs=" + difs + " n=" + n);
        assertEquals(0L, difs, "la posicion de la estructura no coincide con vanilla");
    }

    /** El reductor de frecuencia con frecuencia < 1: aqui se ve si el salt cae en el slot correcto. */
    @Test
    void reductorDeFrecuenciaCoincideConVanilla() {
        int[] c = {34, 8, 0, 10387312};
        float[] frecuencias = {0.05F, 0.2F, 0.5F, 0.9F, 0.999F};
        long difs = 0;
        long n = 0;
        long ciertos = 0;
        for (float frecuencia : frecuencias) {
            RandomSpreadStructurePlacement vanilla = new RandomSpreadStructurePlacement(
                    Vec3i.ZERO, StructurePlacement.FrequencyReductionMethod.DEFAULT,
                    frecuencia, c[3], Optional.empty(), c[0], c[1], RandomSpreadType.LINEAR);
            for (long semilla : SEMILLAS) {
                for (int cx = -48; cx <= 48; cx++) {
                    for (int cz = -48; cz <= 48; cz += 3) {
                        boolean esperado = vanilla.applyAdditionalChunkRestrictions(cx, cz, semilla);
                        boolean mio = EstructurasLcg.probabilityReducer(semilla, cx, cz, c[3], frecuencia);
                        if (esperado != mio) {
                            difs++;
                        }
                        if (esperado) {
                            ciertos++;
                        }
                        n++;
                    }
                }
            }
        }
        System.out.println("[estructuras] frecuencia difs=" + difs + " n=" + n + " ciertos=" + ciertos);
        assertEquals(0L, difs, "el reductor de frecuencia no coincide con vanilla");
        assertTrue(ciertos > 0 && ciertos < n, "el test no ejercita ambos lados del reductor");
    }

    /** El producto CPU tiene que caer exactamente donde vanilla pone el chunk de estructura. */
    @Test
    void productoCoincideConVanillaEnUnaCelda() {
        int lado = 16;
        int halo = 8;
        long semilla = 4242424L;
        int[] params = new int[COLOCACIONES.length * EstructurasRegistro.PASO];
        int[] motivos = new int[COLOCACIONES.length];
        for (int i = 0; i < COLOCACIONES.length; i++) {
            int[] c = COLOCACIONES[i];
            int base = i * EstructurasRegistro.PASO;
            params[base + EstructurasRegistro.P_TIPO] = c[2] == 0
                    ? EstructurasRegistro.TIPO_RANDOM_SPREAD_LINEAL
                    : EstructurasRegistro.TIPO_RANDOM_SPREAD_TRIANGULAR;
            params[base + EstructurasRegistro.P_SPACING] = c[0];
            params[base + EstructurasRegistro.P_SEPARATION] = c[1];
            params[base + EstructurasRegistro.P_SPREAD] = c[2] == 0 ? 1 : 0;
            params[base + EstructurasRegistro.P_SALT] = c[3];
            params[base + EstructurasRegistro.P_ESTRUCTURA] = i;
            params[base + EstructurasRegistro.P_FREQ_BITS] = Float.floatToRawIntBits(1.0F);
            params[base + EstructurasRegistro.P_ORIGEN] = i;
        }
        EstructurasRegistro registro = EstructurasRegistro.manual(semilla, params, motivos);

        EstructurasProducto producto = EstructurasStartCpu.producir(registro, 0, 0, lado, halo);
        assertNotNull(producto);

        long difs = 0;
        long n = 0;
        for (int cx = -halo; cx < lado + halo; cx++) {
            for (int cz = -halo; cz < lado + halo; cz++) {
                for (int i = 0; i < COLOCACIONES.length; i++) {
                    ChunkPos esperado = colocacion(COLOCACIONES[i])
                            .getPotentialStructureChunk(semilla, cx, cz);
                    boolean enVanilla = esperado.x == cx && esperado.z == cz;
                    boolean enProducto = false;
                    for (int k = 0; k < producto.cuantos(cx, cz); k++) {
                        if (producto.saltIdx(cx, cz, k) == i) {
                            enProducto = true;
                        }
                    }
                    if (enVanilla != enProducto) {
                        difs++;
                    }
                    n++;
                }
            }
        }
        System.out.println("[estructuras] producto difs=" + difs + " n=" + n
                + " registros=" + producto.n());
        assertEquals(0L, difs, "el producto CPU no coincide con vanilla");
    }

    /** El kernel contra el oraculo CPU sobre una celda real (1024 chunks, halo 8). */
    @Test
    void kernelCoincideConElOraculoCpu() {
        boolean hayGpu;
        try {
            hayGpu = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            hayGpu = false;
        }
        Assumptions.assumeTrue(hayGpu, "sin device OpenCL: el transporte GPU no se puede probar aqui");

        int lado = 16;
        int halo = 8;
        Random rng = new Random(0xC0FFEE);
        int nSets = 6;
        int[] params = new int[nSets * EstructurasRegistro.PASO];
        int[] motivos = new int[nSets];
        for (int i = 0; i < nSets; i++) {
            int base = i * EstructurasRegistro.PASO;
            int spacing = 8 + rng.nextInt(40);
            int separation = rng.nextInt(Math.max(1, spacing / 2));
            params[base + EstructurasRegistro.P_TIPO] = (i % 2 == 0)
                    ? EstructurasRegistro.TIPO_RANDOM_SPREAD_LINEAL
                    : EstructurasRegistro.TIPO_RANDOM_SPREAD_TRIANGULAR;
            params[base + EstructurasRegistro.P_SPACING] = spacing;
            params[base + EstructurasRegistro.P_SEPARATION] = separation;
            params[base + EstructurasRegistro.P_SPREAD] = (i % 2 == 0) ? 1 : 0;
            params[base + EstructurasRegistro.P_SALT] = 1000 + i * 7919;
            params[base + EstructurasRegistro.P_ESTRUCTURA] = 100 + i;
            params[base + EstructurasRegistro.P_FREQ_BITS] = Float.floatToRawIntBits(
                    i == 5 ? 0.35F : 1.0F);
            params[base + EstructurasRegistro.P_ORIGEN] = i;
        }
        EstructurasRegistro registro = EstructurasRegistro.manual(987654321L, params, motivos);

        EstructurasProducto cpu = EstructurasStartCpu.producir(registro, 0, 0, lado, halo);
        EstructurasProducto gpu = EstructurasStartGpu.producirDirecto(registro, 0, 0, lado, halo);
        assertNotNull(gpu, "el kernel de START no devolvio producto (ver el log de compilacion)");

        int ladoReticula = lado + 2 * halo;
        int n = ladoReticula * ladoReticula;
        long difs = 0;
        for (int lx = 0; lx < ladoReticula; lx++) {
            for (int lz = 0; lz < ladoReticula; lz++) {
                int cx = lx - halo;
                int cz = lz - halo;
                for (int s = 0; s < nSets; s++) {
                    boolean enCpu = false;
                    for (int k = 0; k < cpu.cuantos(cx, cz); k++) {
                        if (cpu.saltIdx(cx, cz, k) == s) {
                            enCpu = true;
                        }
                    }
                    boolean enGpu = false;
                    for (int k = 0; k < gpu.cuantos(cx, cz); k++) {
                        if (gpu.saltIdx(cx, cz, k) == s) {
                            enGpu = true;
                        }
                    }
                    if (enCpu != enGpu) {
                        difs++;
                    }
                }
            }
        }
        System.out.println("[estructuras] kernel difs=" + difs + " n=" + n
                + " registrosCpu=" + cpu.n() + " registrosGpu=" + gpu.n());
        assertEquals(0L, difs, "el kernel GPU no coincide con el oraculo CPU");
        assertTrue(cpu.n() > 0, "la celda de prueba no produjo ni un start: el test no prueba nada");
    }
}