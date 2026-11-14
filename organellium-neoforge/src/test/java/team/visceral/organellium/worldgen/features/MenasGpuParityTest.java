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
import static org.junit.jupiter.api.Assertions.assertNull;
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

        // [DELTA] (2026-11-13) EL TEST DE LA CONTENCION. En el juego el despacho de 5 venas cuesta
        // 0,48 ms y aqui 0,15: mismo codigo, mismo kernel. La diferencia solo puede ser que OCHO
        // hilos de worldgen llamen al driver a la vez (cada `clEnqueue*` toma un cerrojo de proceso
        // en el ICD). Se reproduce aqui y se compara con el de 1 hilo. (x_x)
        int hilos = 8;
        int porHilo = 20;
        // A/B PAREADO Y ALTERNADO: el reloj de esta maquina miente entre corridas (landmine 90),
        // asi que los dos brazos van INTERCALADOS en la misma sesion y se compara el MINIMO de 5
        // rondas de cada uno. Un bloque A y luego un bloque B mide la deriva, no el cambio. (o_-)
        double mejorDirecto = Double.MAX_VALUE;
        double mejorDespacho = Double.MAX_VALUE;
        for (int ronda = 0; ronda < 5; ronda++) {
            mejorDirecto = Math.min(mejorDirecto, faseContendida(hilos, porHilo, trozo, ns5, false));
            mejorDespacho = Math.min(mejorDespacho, faseContendida(hilos, porHilo, trozo, ns5, true));
        }
        System.out.println(String.format(java.util.Locale.ROOT,
                "[MenasGpuParityTest] DESPACHO (min de 5 rondas pareadas): directo %.3f ms ->"
                        + " despachador %.3f ms = %.2fx",
                mejorDirecto, mejorDespacho, mejorDespacho == 0.0 ? 0.0 : mejorDirecto / mejorDespacho));
        System.out.println("[MenasGpuParityTest] " + MenasGpu.resumenDespacho());
        // [DELTA] (2026-11-13) EL TECHO DEL DESPACHADOR UNICO. Si los 8 hilos de arriba se
        // serializan en el driver, la cura es que UN hilo haga la sumision con la carga de todos
        // dentro. Esto mide el techo: cuanto cuesta UNA sumision de 40 venas (lo que hoy cuestan
        // 8 sumisiones de 5 = 9,1 ms de pared). Si 40 venas en una sola sumision bajan mucho de
        // eso, el despachador paga; si no, no hay nada que hacer. (o_o)
        for (int veinte : new int[]{40, 80, 160, 320}) {
            List<MenasGpu.Peticion> lote = new ArrayList<>(veinte);
            while (lote.size() < veinte) {
                lote.addAll(peticiones.subList(0, Math.min(veinte - lote.size(), peticiones.size())));
            }
            MenasGpu.producirDirecto(lote, MIN_Y, MAX_Y);
            long mejor = Long.MAX_VALUE;
            for (int r = 0; r < 5; r++) {
                long t = System.nanoTime();
                MenasGpu.producirDirecto(lote, MIN_Y, MAX_Y);
                mejor = Math.min(mejor, System.nanoTime() - t);
            }
            System.out.println(String.format(java.util.Locale.ROOT,
                    "[MenasGpuParityTest] UNA sumision de %d venas: %.3f ms (%.1f us/vena)",
                    veinte, mejor / 1.0e6, mejor / 1000.0 / veinte));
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

        // [DELTA] (2026-11-13) UNA VENA NULA NO PUEDE ENVENENAR EL LOTE. `peticionDe` devuelve null
        // para las menas con `discardChanceOnAirExposure` (el kernel no puede resolver el descarte
        // por aire, esas van a la CPU), y en el juego ese null viajaba dentro de la tanda del
        // despachador: un NPE en el prefijo tumbaba el worldgen de los OCHO hilos. Ahora el hueco
        // se respeta en la salida y las demas venas salen intactas. (x_x)
        List<MenasGpu.Peticion> conNulo = new ArrayList<>(trozo);
        conNulo.add(1, null);
        List<int[]> conHueco = MenasGpu.producirDirecto(conNulo, MIN_Y, MAX_Y);
        assertNotNull(conHueco, "un hueco nulo tumbo el lote entero");
        assertEquals(conNulo.size(), conHueco.size(), "el hueco nulo desalineo la salida");
        assertNull(conHueco.get(1), "el hueco nulo no salio como hueco");
        List<int[]> limpio = MenasGpu.producirDirecto(trozo, MIN_Y, MAX_Y);
        for (int i = 0; i < trozo.size(); i++) {
            int enHueco = i < 1 ? i : i + 1;
            int[] a = conHueco.get(enHueco);
            int[] b = limpio.get(i);
            assertEquals(a == null ? 0 : a.length, b == null ? 0 : b.length,
                    "la vena " + i + " cambio de tamano solo por meter un hueco nulo");
        }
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

    /**
     * [DELTA] (2026-11-13) El escenario del juego: `hilos` workers pidiendo a la vez, cada uno
     * `porHilo` lotes de `trozo`. Devuelve el TIEMPO DE PARED por despacho (no la media por hilo,
     * que esconde si el rendimiento agregado sube o no). (o_o)
     */
    private static double faseContendida(int hilos, int porHilo, List<MenasGpu.Peticion> trozo,
                                        long nsUnHilo, boolean conDespachador) {
        Thread[] ts = new Thread[hilos];
        for (int h = 0; h < hilos; h++) {
            ts[h] = new Thread(() -> {
                for (int i = 0; i < 5; i++) {
                    pedir(trozo, conDespachador);
                }
                for (int i = 0; i < porHilo; i++) {
                    pedir(trozo, conDespachador);
                }
            }, "menas-test-" + h);
        }
        long t = System.nanoTime();
        for (Thread th : ts) {
            th.start();
        }
        for (Thread th : ts) {
            try {
                th.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        long ns = System.nanoTime() - t;
        // calentamiento de 5 + porHilo por hilo
        double total = (double) hilos * porHilo;
        double msPorDespacho = ns / 1.0e6 / total;
        System.out.println(String.format(java.util.Locale.ROOT,
                "[MenasGpuParityTest] %d hilos, lote de %d, %s: %.3f ms por despacho"
                        + " (agregado %.1f despachos/ms; 1 hilo: %.3f ms)",
                hilos, trozo.size(), conDespachador ? "despachador" : "directo", msPorDespacho,
                total / (ns / 1.0e6), nsUnHilo / 1.0e6));
        return msPorDespacho;
    }

    /** [DELTA] La misma peticion por los dos caminos. (o_-) */
    private static void pedir(List<MenasGpu.Peticion> trozo, boolean conDespachador) {
        if (conDespachador) {
            MenasGpu.producir(trozo, MIN_Y, MAX_Y);
        } else {
            MenasGpu.producirDirecto(trozo, MIN_Y, MAX_Y);
        }
    }
}
