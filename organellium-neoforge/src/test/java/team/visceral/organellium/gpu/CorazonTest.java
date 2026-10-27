package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.corazon.Corazon;
import team.visceral.organellium.worldgen.corazon.CorazonCeldas;
import team.visceral.organellium.worldgen.corazon.CorazonListos;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] I1/I2/I3 PUERTA: <b>LAS CELDAS, EL LISTOS Y EL CORAZON</b>.
 *
 * <p>CUATRO COSAS, que son las que hacen que el Corazon sea un sistema y no un bucle:
 * <ol>
 *   <li>la celda es la region (4x4 alineada) y la misma zona da SIEMPRE la misma celda;</li>
 *   <li>el listos obedece la ruta critica (las que pueden completarse y las mas cercanas primero)
 *       y sigue siendo FIFO con el kill switch apagado;</li>
 *   <li>el Corazon <b>NO ESPERA A LA GPU</b>: si el dueno no la tiene, la PIDE y sigue;</li>
 *   <li>cada celda se entrega UNA vez, y sin GPU el Corazon no se rompe (quedan pendientes).</li>
 * </ol>
 * (o_O)
 */
class CorazonTest {

    @Test
    void laCeldaEsLaRegionAlineada() {
        var c = CorazonCeldas.de(5, 7);
        assertEquals(4, c.chunkX(), "el chunk 5 cae en la celda 4 (alineada a 4)");
        assertEquals(4, c.chunkZ(), "el chunk 7 cae en la celda 4 (alineada a 4)");
        assertEquals(64, c.minBlockX(), "la celda 4 empieza en el bloque 64");
        assertEquals(64, c.ladoBloques(), "la celda mide 64 bloques de lado");

        // Los 4x4 chunks comparten celda; el siguiente NO.
        for (int cx = 4; cx < 8; cx++) {
            for (int cz = 4; cz < 8; cz++) {
                assertEquals(c, CorazonCeldas.de(cx, cz),
                        "el chunk " + cx + "," + cz + " tiene que caer en la misma celda");
                assertTrue(c.contiene(cx, cz), "la celda contiene a su chunk");
            }
        }
        assertFalse(c.contiene(8, 4), "el chunk 8,4 ya es otra celda");
        assertEquals(new CorazonCeldas.Celda(8, 4), CorazonCeldas.de(8, 4));
        assertEquals(new CorazonCeldas.Celda(-4, -4), CorazonCeldas.de(-1, -1),
                "los negativos tambien se alinean hacia abajo (nada de dos celdas por zona)");
        assertTrue(CorazonCeldas.de(0, 0).compareTo(CorazonCeldas.de(0, 4)) < 0,
                "el orden de celdas es determinista (X y despues Z)");
    }

    @Test
    void elListosPorRutaCriticaYPorFifo() {
        var lejos = CorazonCeldas.de(64, 64);
        var cerca = CorazonCeldas.de(0, 0);
        var bloqueada = CorazonCeldas.de(4, 0);
        // "bloqueada" no tiene sus dependencias; las otras dos si.
        java.util.function.Predicate<CorazonCeldas.Celda> deps = c -> !c.equals(bloqueada);

        var ruta = new CorazonListos(deps, true);
        ruta.interes(0, 0);
        ruta.anadir(List.of(lejos, bloqueada, cerca));
        assertEquals(cerca, ruta.tomar(), "con ruta critica: la lista y mas cercana primero");
        assertEquals(lejos, ruta.tomar(), "despues la lista aunque este lejos");
        assertEquals(bloqueada, ruta.tomar(), "la bloqueada al final");

        var fifo = new CorazonListos(deps, false);
        fifo.interes(0, 0);
        fifo.anadir(List.of(lejos, bloqueada, cerca));
        assertEquals(lejos, fifo.tomar(), "el kill switch apagado conserva el FIFO (lo viejo)");
        assertEquals(bloqueada, fifo.tomar());
        assertEquals(cerca, fifo.tomar());
        assertNull(fifo.tomar(), "sin celdas no hay nada que tomar");
    }

    /** Un dueno de mentira: las celdas "listas" las produce cuando se le dice. */
    private static final class DuenoFalso implements Corazon.Dueno {
        final Set<CorazonCeldas.Celda> listas = new HashSet<>();
        final Set<CorazonCeldas.Celda> pedidas = new HashSet<>();
        boolean gpu;

        DuenoFalso(boolean gpu) {
            this.gpu = gpu;
        }

        @Override
        public boolean tiene(CorazonCeldas.Celda celda) {
            return this.gpu && this.listas.contains(celda);
        }

        @Override
        public void pedir(CorazonCeldas.Celda celda) {
            this.pedidas.add(celda);
            if (this.gpu) {
                this.listas.add(celda);   // la GPU produce "al pedir" (en las puertas)
            }
        }
    }

    @Test
    void elCorazonNoEsperaALaGpu() {
        var celda = CorazonCeldas.de(0, 0);
        var dueno = new DuenoFalso(true);
        var entregadas = new java.util.ArrayList<CorazonCeldas.Celda>();
        var corazon = new Corazon(new CorazonListos(null, false), dueno, entregadas::add);
        corazon.listos().anadir(celda);

        // 1) no la tiene => se PIDE y NO se entrega (la CPU no se bloquea).
        assertEquals(Corazon.Resultado.PEDIDA, corazon.paso(),
                "sin la region, el Corazon la pide (nunca espera)");
        assertTrue(entregadas.isEmpty(), "no se entrega lo que la GPU aun no tiene");
        assertEquals(1, corazon.pendientes(), "la celda queda PENDIENTE");
        assertTrue(dueno.pedidas.contains(celda), "el dueno recibio el pedido");

        // 2) la GPU ya la tiene => se ENTREGA.
        assertEquals(Corazon.Resultado.ENTREGADA, corazon.paso(),
                "cuando la region esta, se entrega");
        assertEquals(List.of(celda), entregadas, "la celda se entrega una vez");
        assertTrue(corazon.terminado(), "sin cola y sin pendientes, el Corazon esta terminado");

        // 3) entregar otra vez no duplica.
        corazon.listos().anadir(celda);
        assertEquals(Corazon.Resultado.ENTREGADA, corazon.paso());
        assertEquals(1, entregadas.size(), "una celda se entrega UNA vez");
    }

    @Test
    void elCorazonFuncionaConLaGpuApagada() {
        var dueno = new DuenoFalso(false);
        var entregadas = new java.util.ArrayList<CorazonCeldas.Celda>();
        var corazon = new Corazon(new CorazonListos(null, false), dueno, entregadas::add);
        corazon.listos().anadir(List.of(CorazonCeldas.de(0, 0), CorazonCeldas.de(4, 0)));

        // Con la GPU apagada: se piden todas y no se entrega ninguna.
        assertEquals(Corazon.Resultado.PEDIDA, corazon.paso());
        assertEquals(Corazon.Resultado.PEDIDA, corazon.paso());
        assertEquals(Corazon.Resultado.SIN_TRABAJO, corazon.paso(),
                "sin trabajo no hay nada que hacer (el bucle duerme, no gira)");
        assertTrue(entregadas.isEmpty(), "sin GPU no se entrega nada (pero no se rompe)");
        assertEquals(2, corazon.pendientes(), "las dos celdas quedan pendientes");
        assertFalse(corazon.terminado(), "el Corazon no esta terminado: quedan pendientes");

        // Y si la GPU aparece despues, las pendientes se entregan.
        dueno.gpu = true;
        dueno.listas.addAll(dueno.pedidas);
        assertEquals(Corazon.Resultado.ENTREGADA, corazon.paso());
        assertEquals(Corazon.Resultado.ENTREGADA, corazon.paso());
        assertNotNull(entregadas);
        assertEquals(2, entregadas.size(), "las dos celdas se entregan cuando la GPU llega");
        assertTrue(corazon.terminado(), "y entonces si esta terminado");
    }

    @Test
    void unaRondaNoGiraEnVacio() throws Exception {
        var dueno = new DuenoFalso(false);
        var corazon = new Corazon(new CorazonListos(null, false), dueno, c -> { });
        var ronda = new Corazon.CorazonRonda(corazon, 1_000_000L);
        Thread t = Thread.ofPlatform().daemon(true).unstarted(ronda);
        t.start();
        Thread.sleep(60L);
        ronda.parar();
        t.join(2000L);
        assertFalse(t.isAlive(), "la ronda tiene que terminar cuando se le dice");
        assertTrue(ronda.pasos() < 1000,
                "sin trabajo la ronda duerme (no gira en vacio): pasos=" + ronda.pasos());
    }
}
