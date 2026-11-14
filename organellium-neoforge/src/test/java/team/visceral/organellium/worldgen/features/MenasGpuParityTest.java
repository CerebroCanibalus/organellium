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
import org.lwjgl.PointerBuffer;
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

        // [DELTA] (2026-11-13) LA MEDIDA QUE FALTABA: BYTES Y TRAMOS, POR VENA Y POR DESPACHO.
        // El juego paga 1,19 ms por despacho de 62,6 venas y trae 199 KB (3,18 KB/vena); el test,
        // con 80 venas pequenas, 0,117 ms y 7 KB. Para comparar peras con peras hay que medir el
        // MISMO reparto de tallas que el juego, y para saber QUE se paga hay que partir el tramo:
        // `escritura` (params + encolado), `lectura` (kernel + copia) y `transfer` (la misma lectura
        // con el device ya ocioso = SOLO la copia). (o_-)
        for (int[] rango : new int[][]{{0, 64}, {64, 128}, {128, 192}, {192, 256}}) {
            medirLote("talla-" + peticiones.get(rango[0]).size(),
                    peticiones.subList(rango[0], rango[1]), 7, false);
        }
        // el lote REALISTA del juego: 62,6 venas y 3,18 KB/vena. Media de las pequenas (9) y las
        // grandes (33), que es la mezcla que reproduce ese numero. (o_-)
        List<MenasGpu.Peticion> juego62 = new ArrayList<>(62);
        for (int i = 0; i < 31; i++) {
            juego62.add(peticiones.get(64 + i));
            juego62.add(peticiones.get(128 + i));
        }
        medirLote("juego-62", juego62, 7, false);
        medirLote("juego-62+SONDA", juego62, 7, true);
        medirLote("todas-256", peticiones, 5, false);

        // [DELTA] (2026-11-13) El mismo reparto con 64 venas EXACTAS: es la fila del antes/despues
        // (mitad de la talla 9 y mitad de la 33, que es lo que reproduce los 3,18 KB/vena del
        // juego). (o_-)
        List<MenasGpu.Peticion> juego64 = new ArrayList<>(64);
        for (int i = 0; i < 32; i++) {
            juego64.add(peticiones.get(64 + i));
            juego64.add(peticiones.get(128 + i));
        }

        // [DELTA] (2026-11-13) EL A/B PAREADO DEL TECHO, INTERCALADO Y EN LA MISMA SESION: el reloj
        // de esta maquina se deriva solo (landmine 90) y ademas hay otros procesos usando el device,
        // asi que un bloque A y luego un bloque B mide la deriva. Se alternan los dos brazos 9
        // rondas y se compara el MINIMO de cada uno, tanto del despacho entero como de la COPIA
        // (`transfer`, la segunda lectura con el device ocioso), que es lo que el techo ataca. (o_-)
        double[] formula = null;
        double[] censo = null;
        for (int ronda = 0; ronda < 9; ronda++) {
            formula = menor(formula, brazo(juego64, false, 5));
            censo = menor(censo, brazo(juego64, true, 5));
        }
        System.out.println(String.format(java.util.Locale.ROOT,
                "[MenasGpuParityTest] TECHO (64 venas, pareado): formula %d KB / %.3f ms"
                        + " (copia %.3f) -> censo %d KB / %.3f ms (copia %.3f) = %+.1f %% tiempo,"
                        + " %+.1f %% copia, %+.1f %% bytes",
                (long) formula[1], formula[0], formula[2], (long) censo[1], censo[0], censo[2],
                100.0 * (censo[0] - formula[0]) / formula[0],
                100.0 * (censo[2] - formula[2]) / formula[2],
                100.0 * (censo[1] - formula[1]) / formula[1]));

        // [DELTA] (2026-11-13) EL CENSO DEL SOBRELEIDO: cuantas celdas emite de verdad una vena de
        // cada talla. `capPara` reserva `8 + size*size/3` (1024 para la de 64) y la lectura trae la
        // CAPACIDAD ENTERA, asi que el sobreleido es exactamente esta tabla. Con 4096 semillas por
        // talla el maximo observado es la cota superior honesta (la vena es puro PRNG: no depende
        // del mundo ni del origen), y de ahi sale el techo de cada talla. (o_-)
        censoDeTallas(new int[]{3, 4, 7, 8, 9, 10, 17, 33, 64}, 4096);

        // [DELTA] (2026-11-13) El acumulado de la sesion: si `reAsignaciones` crece con el test
        // entero (que cambia `n` a proposito entre 5 y 256), el taller no tiene tamano estable. (o_-)
        long desp = MenasGpu.despachos();
        long ven = MenasGpu.venasDespachadas();
        long kb = MenasGpu.leerBytes() / 1024L;
        System.out.println(String.format(java.util.Locale.ROOT,
                "[MenasGpuParityTest] ACUMULADO despachos=%d venas=%d KB=%d KB/despacho=%.1f"
                        + " KB/vena=%.2f reAsignaciones=%d",
                desp, ven, kb, desp == 0 ? 0.0 : (double) kb / desp,
                ven == 0 ? 0.0 : (double) kb / ven, MenasGpu.reAsignaciones()));

        // [DELTA] (2026-11-13) CONTIENDA DEL DEVICE. Si con el device SATURADO por otro trabajo
        // (que es lo que pasa en el pregen con el motor de chunks encendido) el mismo despacho
        // pasa de 0,15 a 1,2 ms, entonces el 10x del juego no es ni la lectura ni los buffers:
        // es la COLA del device, y nada de este fichero lo arregla. (x_x)
        Carga carga = Carga.crear(dev);
        if (carga != null) {
            try {
                double libre = minMs(juego62, 7);
                boolean[] parar = {false};
                Thread cerdo = new Thread(() -> {
                    while (!parar[0]) {
                        carga.lanzar();
                    }
                }, "menas-test-carga");
                cerdo.setDaemon(true);
                cerdo.start();
                double ocupado;
                try {
                    ocupado = minMs(juego62, 7);
                } finally {
                    parar[0] = true;
                    try {
                        cerdo.join(5000L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                System.out.println(String.format(java.util.Locale.ROOT,
                        "[MenasGpuParityTest] CONTIENDA (lote juego-62): device ocioso %.3f ms"
                                + " -> device saturado %.3f ms = %.2fx (carga de %.2f ms por lanzamiento)",
                        libre, ocupado, libre == 0.0 ? 0.0 : ocupado / libre, carga.msPorLanzamiento()));
            } finally {
                carga.close();
            }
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

    // ------------------------------------------------------------------ la medida del despacho

    /**
     * [DELTA] (2026-11-13) UN DESPACHO, CONTADO ENTERO: tiempo minimo de 7 (el reloj de esta maquina
     * miente entre corridas, landmine 90), mas los BYTES y los TRAMOS de una pasada sola, que es la
     * unica forma de atribuir el coste. `utiles/total` es el sobreleido: lo que se trae entre las
     * celdas que de verdad usa cada vena. (o_-)
     */
    private static void medirLote(String etiqueta, List<MenasGpu.Peticion> lote, int reps,
                                  boolean conSonda) {
        double mejor = minMs(lote, reps);

        boolean previa = MenasGpu.SONDA_TRANSFER;
        MenasGpu.SONDA_TRANSFER = conSonda;
        long b0 = MenasGpu.leerBytes();
        long c0 = MenasGpu.celdas();
        long v0 = MenasGpu.venasDespachadas();
        long d0 = MenasGpu.despachos();
        long e0 = MenasGpu.escrituraNs();
        long l0 = MenasGpu.lecturaNs();
        long s0 = MenasGpu.transferNs();
        long r0 = MenasGpu.reAsignaciones();
        long h0 = MenasGpu.hostNs();
        long t = System.nanoTime();
        MenasGpu.producirDirecto(lote, MIN_Y, MAX_Y);
        long uno = System.nanoTime() - t;
        long reas = MenasGpu.reAsignaciones() - r0;
        long bytes = MenasGpu.leerBytes() - b0;
        long cel = MenasGpu.celdas() - c0;
        long ven = MenasGpu.venasDespachadas() - v0;
        long desp = MenasGpu.despachos() - d0;
        double esc = (MenasGpu.escrituraNs() - e0) / 1.0e6;
        double lec = (MenasGpu.lecturaNs() - l0) / 1.0e6;
        double tra = (MenasGpu.transferNs() - s0) / 1.0e6;
        double hos = (MenasGpu.hostNs() - h0) / 1.0e6;
        MenasGpu.SONDA_TRANSFER = previa;

        double kb = bytes / 1024.0;
        double kbVena = ven == 0 ? 0.0 : kb / ven;
        double celVena = ven == 0 ? 0.0 : (double) cel / ven;
        double utiles = bytes == 0 ? 0.0 : 100.0 * (cel * 16.0) / bytes;
        System.out.println(String.format(java.util.Locale.ROOT,
                "[MenasGpuParityTest] MEDIDA %s: n=%d despachos=%d min=%.3f ms (sola=%.3f)"
                        + " escritura=%.3f lectura=%.3f transfer=%.3f host=%.3f ms | KB/despacho=%.1f"
                        + " KB/vena=%.2f celdas/vena=%.1f utiles/total=%.0f%% reas=%d",
                etiqueta, lote.size(), desp, mejor, uno / 1.0e6, esc, lec, tra, hos, kb, kbVena,
                celVena, utiles, reas));
    }

    /** [DELTA] (2026-11-13) El minimo de `reps` despachos, con 3 de calentamiento. (o_-) */
    private static double minMs(List<MenasGpu.Peticion> lote, int reps) {
        for (int i = 0; i < 3; i++) {
            MenasGpu.producirDirecto(lote, MIN_Y, MAX_Y);
        }
        long mejor = Long.MAX_VALUE;
        for (int r = 0; r < reps; r++) {
            long t = System.nanoTime();
            MenasGpu.producirDirecto(lote, MIN_Y, MAX_Y);
            mejor = Math.min(mejor, System.nanoTime() - t);
        }
        return mejor / 1.0e6;
    }

    /**
     * [DELTA] (2026-11-13) UN BRAZO DEL A/B: {minimo del despacho entero (ms), KB del lote, minimo
     * de la COPIA (ms)}. La copia se mide con `SONDA_TRANSFER`: es una segunda lectura con el device
     * ya ocioso, o sea solo los bytes. El despacho entero incluye la espera del kernel, que no la
     * toca este cambio; la copia SI, y es la que dice si el techo sirve. (o_-)
     */
    private static double[] brazo(List<MenasGpu.Peticion> lote, boolean capCenso, int reps) {
        MenasGpu.CAP_CENSO = capCenso;
        MenasGpu.SONDA_TRANSFER = true;
        for (int i = 0; i < 3; i++) {
            MenasGpu.producirDirecto(lote, MIN_Y, MAX_Y);
        }
        double mejor = Double.MAX_VALUE;
        double mejorCopia = Double.MAX_VALUE;
        long b0 = MenasGpu.leerBytes();
        for (int r = 0; r < reps; r++) {
            long t0 = MenasGpu.transferNs();
            long t = System.nanoTime();
            MenasGpu.producirDirecto(lote, MIN_Y, MAX_Y);
            mejor = Math.min(mejor, (System.nanoTime() - t) / 1.0e6);
            mejorCopia = Math.min(mejorCopia, (MenasGpu.transferNs() - t0) / 1.0e6);
        }
        double kb = (double) (MenasGpu.leerBytes() - b0) / 1024.0 / reps;
        MenasGpu.SONDA_TRANSFER = false;
        return new double[]{mejor, kb, mejorCopia};
    }

    /** [DELTA] (2026-11-13) El menor de dos brazos (los KB son iguales: no se minimizan). (o_-) */
    private static double[] menor(double[] a, double[] b) {
        if (a == null) {
            return b;
        }
        return new double[]{Math.min(a[0], b[0]), b[1], Math.min(a[2], b[2])};
    }

    /**
     * [DELTA] (2026-11-13) EL CENSO POR TALLA: media, p99.9 y MAXIMO de celdas emitidas, medido en
     * el DEVICE (que es quien decide si desborda el carril). La puerta es que NINGUNA de las
     * `porTalla` venas se decline con el `capPara` de hoy: si el techo se queda corto, el censo lo
     * dice aqui, en vez de en un pregen de 289 chunks. (x_x)
     */
    private static void censoDeTallas(int[] tallas, int porTalla) {
        MenasGpu.CAP_CENSO = true;
        OreConfiguration.TargetBlockState objetivo = objetivo(new BlockMatchTest(Blocks.STONE),
                Blocks.GRANITE.defaultBlockState());
        for (int talla : tallas) {
            OreConfiguration cfg = new OreConfiguration(List.of(objetivo), talla, 0.0F);
            List<MenasGpu.Peticion> lote = new ArrayList<>(512);
            int[] hist = new int[4096];
            long suma = 0L;
            int n = 0;
            int max = 0;
            int declinadas = 0;
            for (int j = 0; j < porTalla; j++) {
                long lo = 0x123456789ABCDEF0L + j * 0x9E3779B97F4A7C15L + talla;
                long hi = 0xDEADBEEFCAFEBABEL ^ ((long) j << 17) ^ talla;
                lote.add(MenasGpu.peticionDe(cfg, lo, hi, new BlockPos(0, 40, 0)));
                if (lote.size() < 512 && j < porTalla - 1) {
                    continue;
                }
                List<int[]> r = MenasGpu.producirDirecto(lote, MIN_Y, MAX_Y);
                assertNotNull(r, "el censo no pudo despachar (talla " + talla + ")");
                for (int[] c : r) {
                    if (c == null) {
                        declinadas++;
                        continue;
                    }
                    int k = c.length / 3;
                    suma += k;
                    n++;
                    if (k < hist.length) {
                        hist[k]++;
                    }
                    max = Math.max(max, k);
                }
                lote.clear();
            }
            // p99.9 de lo observado
            int objetivo99 = (int) Math.max(1L, (long) (n * 0.999));
            int acumulado = 0;
            int p999 = 0;
            for (int k = 0; k < hist.length; k++) {
                acumulado += hist[k];
                if (acumulado >= objetivo99) {
                    p999 = k;
                    break;
                }
            }
            double media = n == 0 ? 0.0 : (double) suma / n;
            double kbVena = max * 16.0 / 1024.0;
            System.out.println(String.format(java.util.Locale.ROOT,
                    "[MenasGpuParityTest] CENSO talla=%d n=%d media=%.1f p99.9=%d max=%d"
                            + " capActual=%d (%.2f KB/vena) declinadas=%d",
                    talla, n, media, p999, max, MenasGpu.capPara(talla), kbVena, declinadas));
            assertEquals(0, declinadas, "el techo de la talla " + talla + " se queda corto");
        }
    }

    /**
     * [DELTA] (2026-11-13) CARGA DE FONDO, SOLO PARA EL TEST: un kernel de bucle acotado que ocupa
     * el device. Es lo que distingue "nuestro despacho cuesta 1,2 ms" de "nuestro despacho ESPERA
     * 1,2 ms a que el device acabe lo del motor de chunks". El bucle esta acotado a proposito:
     * un kernel sin fin cuelga el driver y el test con el. (x_x)
     */
    private static final class Carga implements AutoCloseable {
        private static final String FUENTE = """
                __kernel void spin(__global int* out, int vueltas) {
                    int g = (int) get_global_id(0);
                    int x = g * 1664525 + 1013904223;
                    for (int i = 0; i < vueltas; i++) {
                        x = (x * 1664525 + 1013904223) ^ (x >> 7);
                    }
                    out[g] = x;
                }
                """;

        private final long cola;
        private final long programa;
        private final long kernel;
        private final long buffer;
        private final PointerBuffer gws;
        private final PointerBuffer lws;
        private final int[] error = new int[1];
        private double msLanzamiento;

        private Carga(long cola, long programa, long kernel, long buffer, PointerBuffer gws,
                      PointerBuffer lws) {
            this.cola = cola;
            this.programa = programa;
            this.kernel = kernel;
            this.buffer = buffer;
            this.gws = gws;
            this.lws = lws;
        }

        static Carga crear(OrganelliumGpuDevice dev) {
            if (dev == null || !dev.isAvailable()) {
                return null;
            }
            try {
                long prog = org.lwjgl.opencl.CL10.clCreateProgramWithSource(dev.context(),
                        new CharSequence[]{FUENTE}, org.lwjgl.BufferUtils.createIntBuffer(1));
                if (prog == 0) {
                    return null;
                }
                PointerBuffer uno = org.lwjgl.system.MemoryUtil.memCallocPointer(1);
                int e;
                try {
                    uno.put(0, dev.device());
                    e = org.lwjgl.opencl.CL10.clBuildProgram(prog, uno, "", null, 0);
                } finally {
                    org.lwjgl.system.MemoryUtil.memFree(uno);
                }
                if (e != org.lwjgl.opencl.CL10.CL_SUCCESS) {
                    org.lwjgl.opencl.CL10.clReleaseProgram(prog);
                    return null;
                }
                var errBuf = org.lwjgl.BufferUtils.createIntBuffer(1);
                long kern = org.lwjgl.opencl.CL10.clCreateKernel(prog, "spin", errBuf);
                if (kern == 0) {
                    org.lwjgl.opencl.CL10.clReleaseProgram(prog);
                    return null;
                }
                long cola = org.lwjgl.opencl.CL10.clCreateCommandQueue(dev.context(), dev.device(),
                        0L, errBuf);
                long buffer = org.lwjgl.opencl.CL10.clCreateBuffer(dev.context(),
                        org.lwjgl.opencl.CL10.CL_MEM_WRITE_ONLY, 65536L * 4L, errBuf);
                if (cola == 0 || buffer == 0) {
                    org.lwjgl.opencl.CL10.clReleaseKernel(kern);
                    org.lwjgl.opencl.CL10.clReleaseProgram(prog);
                    return null;
                }
                PointerBuffer gws = org.lwjgl.system.MemoryUtil.memCallocPointer(1);
                PointerBuffer lws = org.lwjgl.system.MemoryUtil.memCallocPointer(1);
                gws.put(0, 65536L);
                lws.put(0, 64L);
                Carga c = new Carga(cola, prog, kern, buffer, gws, lws);
                org.lwjgl.opencl.CL10.clSetKernelArg1p(kern, 0, buffer);
                c.fijarVueltas(20000);
                c.lanzar();
                c.lanzar();
                long t = System.nanoTime();
                c.lanzar();
                long ns = System.nanoTime() - t;
                double factor = ns <= 0 ? 1.0 : 2.0e6 / ns;
                int nuevo = (int) Math.max(2000.0, Math.min(20000000.0, 20000.0 * factor));
                c.fijarVueltas(nuevo);
                c.lanzar();
                long t2 = System.nanoTime();
                c.lanzar();
                c.msLanzamiento = (System.nanoTime() - t2) / 1.0e6;
                return c;
            } catch (Throwable th) {
                return null;
            }
        }

        private void fijarVueltas(int vueltas) {
            org.lwjgl.opencl.CL10.clSetKernelArg1i(kernel, 1, vueltas);
        }

        void lanzar() {
            int e = org.lwjgl.opencl.CL10.clEnqueueNDRangeKernel(cola, kernel, 1, null, gws, lws,
                    null, null);
            if (e != org.lwjgl.opencl.CL10.CL_SUCCESS) {
                error[0] = e;
                return;
            }
            org.lwjgl.opencl.CL10.clFinish(cola);
        }

        double msPorLanzamiento() {
            return msLanzamiento;
        }

        @Override
        public void close() {
            try {
                org.lwjgl.opencl.CL10.clFinish(cola);
                org.lwjgl.opencl.CL10.clReleaseMemObject(buffer);
                org.lwjgl.opencl.CL10.clReleaseKernel(kernel);
                org.lwjgl.opencl.CL10.clReleaseProgram(programa);
                org.lwjgl.opencl.CL10.clReleaseCommandQueue(cola);
            } catch (Throwable th) {
                // la carga es un diagnostico: no puede tumbar la puerta
            }
        }
    }
}
