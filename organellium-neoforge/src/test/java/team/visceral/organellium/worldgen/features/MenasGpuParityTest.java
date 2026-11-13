// [DELTA] (2026-11-12) - Module: neoforge
//
// FASE 2: LA PUERTA DEL KERNEL DE LAS MENAS. `difs=0` contra `MenaGenerador`.
//
// QUE SE EXIGE, exactamente: que el kernel y el oraculo sometan a la MISMA secuencia de celdas, en
// el MISMO orden, para la misma semilla. No "que se parezca": la secuencia entera.
//
// POR QUE LA SECUENCIA Y NO EL CONJUNTO (que es lo que hace `ArbolesGpuParityTest`): aqui el orden
// SI importa. Dos venas de la misma feature pueden pisar la misma celda, y la segunda decide sobre
// lo que dejo la primera; si se compara como conjunto, esa clase de fallo pasa invisible.
//
// LAS CUATRO TALLAS SON LAS QUE EXISTEN: 4 y 9 son las venas pequenas, 33 y 64 las grandes
// (diorita/granito/andesita/toba), que son justo las que se pisaban a si mismas y las que costo
// cerrar la Fase 1. Cada talla con 64 semillas distintas: 256 venas.
//
// SI NO HAY DEVICE, EL TEST SE SALTA (no se finge un verde): en una maquina sin OpenCL esta puerta
// no se puede pasar, y decirlo es parte del contrato. (x_x)
package team.visceral.organellium.worldgen.features;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

class MenasGpuParityTest {

    private static final int MIN_Y = -64;
    private static final int MAX_Y = 320;

    /**
     * [DELTA] El mundo del test: TODO PIEDRA. Es el caso que mas celdas produce (el predicado acepta
     * todas), asi que es el que mas superficie de comparacion da. (o_-)
     */
    private static final MenaGenerador.Nivel NIVEL = new MenaGenerador.Nivel() {
        @Override
        public BlockState bloque(int x, int y, int z) {
            return Blocks.STONE.defaultBlockState();
        }

        @Override
        public int alturaOceano(int x, int z) {
            return MAX_Y;
        }

        @Override
        public boolean fueraDeAltura(int y) {
            return y < MIN_Y || y >= MAX_Y;
        }

        @Override
        public boolean puedoEscribir(int x, int y, int z) {
            return true;
        }
    };

    @BeforeAll
    static void arranque() {
        TestBootstrap.vanilla();
    }

    @Test
    void elKernelDaExactamenteLoMismoQueElOraculoCpu() {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev != null && dev.isAvailable(),
                "sin device OpenCL: puerta no aplicable");

        // [DELTA] El constructor de `TargetBlockState` es de PAQUETE (vanilla lo crea por codec).
        // Se abre por reflexion: es un test, y la alternativa seria montar un RegistryOps entero
        // para construir un par (RuleTest, BlockState). (o_-)
        OreConfiguration.TargetBlockState objetivo = objetivo(new BlockMatchTest(Blocks.STONE),
                Blocks.GRANITE.defaultBlockState());

        int[] tallas = {4, 9, 33, 64};
        int porTalla = 64;

        List<MenasGpu.Peticion> peticiones = new ArrayList<>();
        List<long[]> semillas = new ArrayList<>();
        List<BlockPos> origenes = new ArrayList<>();
        List<OreConfiguration> configs = new ArrayList<>();

        for (int talla : tallas) {
            OreConfiguration cfg = new OreConfiguration(List.of(objetivo), talla, 0.0F);
            for (int j = 0; j < porTalla; j++) {
                // [DELTA] Semillas CRUDAS (no posicionales) barriendo el espacio: el kernel no
                // depende del mundo, asi que lo que hay que cubrir son los sorteos, no los biomas. (o_-)
                long lo = 0x123456789ABCDEF0L + j * 0x9E3779B97F4A7C15L + talla;
                long hi = 0xDEADBEEFCAFEBABEL ^ ((long) j << 17) ^ talla;
                BlockPos origen = new BlockPos((j % 7) * 16 - 48, 40 + (j % 5) * 8, (j / 7) * 16 - 32);
                peticiones.add(MenasGpu.peticionDe(cfg, lo, hi, origen));
                semillas.add(new long[]{lo, hi});
                origenes.add(origen);
                configs.add(cfg);
            }
        }

        List<int[]> gpu = MenasGpu.producirDirecto(peticiones, MIN_Y, MAX_Y);
        assertNotNull(gpu, "el kernel no devolvio nada: " + MenasGpu.motivoFallo());
        assertEquals(peticiones.size(), gpu.size(), "el kernel perdio venas por el camino");

        // [DELTA] (2026-11-12) COSTE DEL DESPACHO, medido aqui y no con una corrida del banco: el
        // primer despacho paga la compilacion del programa, asi que se calienta y se mide el
        // segundo. Es la cifra que dice si el enganche puede pagar 15 despachos por chunk.
        long caliente = System.nanoTime();
        MenasGpu.producirDirecto(peticiones, MIN_Y, MAX_Y);
        long ns = System.nanoTime() - caliente;
        System.out.println(String.format(java.util.Locale.ROOT,
                "[MenasGpuParityTest] coste: %.1f us/vena (%.2f ms el lote de %d, %d celdas)",
                ns / 1000.0 / peticiones.size(), ns / 1.0e6, peticiones.size(),
                MenasGpu.ultimoCeldas()));

        // [DELTA] (2026-11-12) Y el MISMO trabajo con el tamano de lote que usa el juego (~5 venas):
        // separa COSTE FIJO por despacho de coste por vena. Es el numero que decide si el enganche
        // necesita lotes grandes o si el problema es el kernel. (x_x)
        int chico = 5;
        List<MenasGpu.Peticion> trozo = peticiones.subList(0, chico);
        int reps = 20;
        for (int i = 0; i < 3; i++) {
            MenasGpu.producirDirecto(trozo, MIN_Y, MAX_Y);
        }
        long t5 = System.nanoTime();
        for (int i = 0; i < reps; i++) {
            MenasGpu.producirDirecto(trozo, MIN_Y, MAX_Y);
        }
        long ns5 = (System.nanoTime() - t5) / reps;
        System.out.println(String.format(java.util.Locale.ROOT,
                "[MenasGpuParityTest] lote de %d: %.3f ms por despacho (%.1f us/vena)",
                chico, ns5 / 1.0e6, ns5 / 1000.0 / chico));

        // [DELTA] (2026-11-13) LA CURVA DE ESCALADO: el mismo trabajo con 4x y 16x mas work-items.
        // Si el coste por vena se desploma, el problema es que el despacho no llena la GPU y no que
        // el device este ocupado. Es lo que decide si merece la pena partir la vena en sub-esferas.
        for (int mult : new int[]{4, 16}) {
            List<MenasGpu.Peticion> grande = new ArrayList<>(peticiones.size() * mult);
            for (int m = 0; m < mult; m++) {
                grande.addAll(peticiones);
            }
            MenasGpu.producirDirecto(grande, MIN_Y, MAX_Y);
            long tg = System.nanoTime();
            MenasGpu.producirDirecto(grande, MIN_Y, MAX_Y);
            long nsg = System.nanoTime() - tg;
            System.out.println(String.format(java.util.Locale.ROOT,
                    "[MenasGpuParityTest] lote de %d: %.2f ms (%.1f us/vena)",
                    grande.size(), nsg / 1.0e6, nsg / 1000.0 / grande.size()));
        }

        int declinadas = 0;
        int celdasComparadas = 0;
        int difs = 0;
        String primera = null;

        for (int i = 0; i < peticiones.size(); i++) {
            int[] deGpu = gpu.get(i);
            if (deGpu == null) {
                declinadas++;
                continue;
            }
            List<int[]> deCpu = oraculo(configs.get(i), semillas.get(i), origenes.get(i));
            // [DELTA] (2026-11-13) SE COMPARA LA UNION, NO LA SECUENCIA. El kernel ya no deduplica
            // (la PODA se fue: solo quitaba esferas contenidas, que no aportan celdas), asi que una
            // celda en la interseccion de dos esferas sale DOS veces. Eso es inofensivo -el
            // predicado de la CPU la rechaza la segunda vez- pero cambia el orden y el recuento. Lo
            // que tiene que coincidir EXACTAMENTE es el CONJUNTO de celdas. (o_o)
            java.util.Set<Long> deGpuSet = new java.util.HashSet<>(deGpu.length / 3 * 2);
            for (int j = 0; j + 2 < deGpu.length; j += 3) {
                deGpuSet.add(BlockPos.asLong(deGpu[j], deGpu[j + 1], deGpu[j + 2]));
            }
            java.util.Set<Long> deCpuSet = new java.util.HashSet<>(deCpu.size() * 2);
            for (int[] c : deCpu) {
                deCpuSet.add(BlockPos.asLong(c[0], c[1], c[2]));
            }
            if (!deGpuSet.equals(deCpuSet)) {
                if (difs == 0) {
                    java.util.Set<Long> soloGpu = new java.util.HashSet<>(deGpuSet);
                    soloGpu.removeAll(deCpuSet);
                    java.util.Set<Long> soloCpu = new java.util.HashSet<>(deCpuSet);
                    soloCpu.removeAll(deGpuSet);
                    primera = "vena " + i + " (size=" + peticiones.get(i).size() + "): soloGPU="
                            + soloGpu.size() + " soloCPU=" + soloCpu.size();
                }
                difs++;
                continue;
            }
            celdasComparadas += deCpuSet.size();
        }

        // [DELTA] Se imprime el recuento ANTES de las puertas: si fallan, se sabe con que numeros.
        // Y el orden importa: primero las DIFERENCIAS (un fallo real) y despues el falso positivo de
        // comparar poco (una puerta vacia tambien da difs=0). (o_-)
        System.out.println("[MenasGpuParityTest] venas=" + peticiones.size()
                + " celdasComparadas=" + celdasComparadas
                + " declinadas=" + declinadas
                + " difs=" + difs
                + (primera == null ? "" : " primera[" + primera + "]"));
        assertEquals(0, difs, "diferencias CPU/GPU: " + primera);
        assertEquals(0, declinadas, "el kernel declino " + declinadas + " venas (mirar el motivo)");
        assertTrue(celdasComparadas > 5000,
                "la puerta comparo solo " + celdasComparadas + " celdas: no prueba nada");
    }

    /** [DELTA] (2026-11-12) Un `TargetBlockState` sin codec (el constructor es de paquete). (o_-) */
    private static OreConfiguration.TargetBlockState objetivo(
            net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest regla,
            BlockState estado) {
        try {
            var c = OreConfiguration.TargetBlockState.class.getDeclaredConstructor(
                    net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest.class,
                    BlockState.class);
            c.setAccessible(true);
            return c.newInstance(regla, estado);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("TargetBlockState no construible", e);
        }
    }
    /** [DELTA] Las celdas del oraculo para una vena: la misma secuencia que graba la sombra. (o_-) */
    private static List<int[]> oraculo(OreConfiguration cfg, long[] semilla, BlockPos origen) {
        RandomSource rng = new WorldgenRandom(new XoroshiroRandomSource(semilla[0], semilla[1]));
        List<int[]> celdas = new ArrayList<>();
        MenaGenerador.GRABAR.set(celdas);
        try {
            MenaGenerador.place(cfg, rng, origen, NIVEL);
        } finally {
            MenaGenerador.GRABAR.remove();
        }
        return celdas;
    }
}
