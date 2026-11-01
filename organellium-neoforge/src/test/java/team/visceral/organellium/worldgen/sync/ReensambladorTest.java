// [DELTA] (2026-10-31) - Module: neoforge
//
// EL CONTRATO DEL REENSAMBLADOR: las piezas de una celda se juntan, y lo que no llega se tira.
//
// QUE SE FIJA:
//   1. Las piezas en CUALQUIER ORDEN dan la celda byte-identica (la red no garantiza el orden).
//   2. Una celda a medias se TIRA por timeout y libera su memoria (con un contador, no con un
//      `sleep` largo: el timeout se simula con el reloj).
//   3. El tope de celdas a la vez: un servidor que manda celdas sin parar no puede comerse la
//      memoria del cliente.
//
// POR QUE EL ORDEN NO SE SUPONE: la red es una tuberia y las piezas pueden llegar en cualquier
// orden (y el troceado de NeoForge, si lo usara, tambien). Un reensamblador que supone el orden
// pinta celdas corruptas sin decir nada. (x_x)
package team.visceral.organellium.worldgen.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

class ReensambladorTest {

    /** Un patron de bytes que se reconoce: si el reensamblador lose uno, se ve. (o_-) */
    private static byte[] datos(int largo) {
        byte[] d = new byte[largo];
        for (int i = 0; i < largo; i++) {
            d[i] = (byte) (i * 31 + 7);
        }
        return d;
    }

    private static List<CeldaPayload> piezas(long celda, byte[] datos) {
        int piezas = CeldaSerializada.piezasDe(datos.length);
        List<CeldaPayload> out = new ArrayList<>();
        for (int i = 0; i < piezas; i++) {
            int off = i * CeldaSerializada.TAMANO_PIEZA;
            int len = Math.min(CeldaSerializada.TAMANO_PIEZA, datos.length - off);
            byte[] trozo = Arrays.copyOfRange(datos, off, off + len);
            out.add(new CeldaPayload(celda, i, piezas, datos.length, trozo));
        }
        return out;
    }

    /** LAS PIEZAS EN OTRO ORDEN: la celda sale byte-identica. (o_-) */
    @Test
    void lasPiezasEnOtroOrdenDanLaCeldaIgual() {
        byte[] original = datos(200_000);
        List<CeldaPayload> lista = piezas(42L, original);
        assertTrue(lista.size() > 1, "la celda tiene que caber en varias piezas para esta prueba");

        Reensamblador r = new Reensamblador();
        List<CeldaPayload> revueltas = new ArrayList<>(lista);
        Collections.reverse(revueltas);

        Reensamblador.Completa completa = null;
        for (CeldaPayload p : revueltas) {
            Reensamblador.Completa c = r.recibir(p, 1000L);
            if (c != null) {
                completa = c;
            }
        }

        assertNotNull(completa, "la celda tiene que estar completa");
        assertArrayEquals(original, completa.datos(), "la celda reensamblada es byte-identica");
        assertEquals(42L, completa.celda());
        assertEquals(0, r.enVuelo(), "una celda completa no queda a medias");
        assertEquals(1, r.celdasCompletas());
    }

    /** Y EN ORDEN TAMBIEN (el camino normal). (o_-) */
    @Test
    void lasPiezasEnOrdenDanLaCeldaIgual() {
        byte[] original = datos(70_000);
        Reensamblador r = new Reensamblador();
        Reensamblador.Completa completa = null;
        for (CeldaPayload p : piezas(7L, original)) {
            Reensamblador.Completa c = r.recibir(p, 1000L);
            if (c != null) {
                completa = c;
            }
        }
        assertNotNull(completa);
        assertArrayEquals(original, completa.datos());
    }

    /**
     * EL TIMEOUT: una celda a medias se tira y libera su memoria. El reloj se simula (no se
     * duerme): con `timeoutMs` de 1000, purgar en `ahora + 2000` la tiene que tirar. (o_-)
     */
    @Test
    void laCeldaAMediasSeTiraPorTimeout() {
        byte[] original = datos(200_000);
        List<CeldaPayload> lista = piezas(9L, original);

        Reensamblador r = new Reensamblador(8, 1_000L);
        r.recibir(lista.get(0), 0L);
        r.recibir(lista.get(1), 10L);

        assertEquals(1, r.enVuelo(), "la celda esta a medias");
        assertEquals(0, r.timeouts(), "todavia no ha caducado");

        assertEquals(0, r.purgar(500L), "a los 500 ms todavia no caduca");
        assertEquals(1, r.enVuelo(), "y sigue a medias");

        assertEquals(1, r.purgar(2_000L), "a los 2 s caduca");
        assertEquals(0, r.enVuelo(), "la celda a medias se tira y libera su memoria");
        assertEquals(1, r.timeouts(), "y se cuenta");
    }

    /** EL TOPE DE CELDAS A LA VEZ: la tercera celda no entra. (o_O) */
    @Test
    void elTopeDeCeldasEnVueloSeRespeta() {
        byte[] original = datos(200_000);
        Reensamblador r = new Reensamblador(2, 60_000L);

        r.recibir(piezas(1L, original).get(0), 0L);
        r.recibir(piezas(2L, original).get(0), 0L);
        assertEquals(2, r.enVuelo());

        assertNull(r.recibir(piezas(3L, original).get(0), 0L), "la tercera celda no entra");
        assertEquals(2, r.enVuelo(), "el tope no se pasa");
        assertEquals(1, r.rechazadas(), "y se cuenta");
    }

    /** UNA PIEZA INVALIDA no cuela: el `largoTotal` del servidor no puede pedir memoria infinita. (x_x) */
    @Test
    void unaPiezaInvalidaSeRechaza() {
        Reensamblador r = new Reensamblador();
        // Dice que la celda son 100 MB: por encima del tope.
        CeldaPayload mala = new CeldaPayload(1L, 0, 1600, 100 * 1024 * 1024, new byte[16]);
        assertNull(r.recibir(mala, 0L));
        assertEquals(0, r.enVuelo());
        assertEquals(1, r.rechazadas());
    }

    /** Y una pieza que no encaja en el `largoTotal` tampoco. (x_x) */
    @Test
    void unaPiezaQueNoCabeSeRechaza() {
        Reensamblador r = new Reensamblador();
        // Dice 2 piezas pero solo cabe 1: el numero de piezas tiene que cuadrar con el largo.
        CeldaPayload mala = new CeldaPayload(1L, 0, 2, 1000, new byte[1000]);
        assertNull(r.recibir(mala, 0L));
        assertEquals(1, r.rechazadas());
    }
}
