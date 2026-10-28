// [DELTA] (2026-10-27) ADR-0020 / pastoreo-total P1. Gate de la DEMANDA con refcount: N
// exigencias -> una clave, objetivo = max(viejo, nuevo), soltar devuelve true SOLO al caer la
// ultima (0 fugas = puerta de P1), vivos() ascendente y limpiar() sin residuo. (o_O)
package team.visceral.organellium.worldgen.pastor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

class TicketsTest {

    @Test
    void exigirCuentaYObjetivoEsElMaximo() {
        PastorTickets tickets = new PastorTickets();
        assertEquals(-1, tickets.objetivo(10), "clave virgen: -1");

        tickets.exigir(10, 3);
        assertEquals(3, tickets.objetivo(10));

        tickets.exigir(10, 7);
        assertEquals(7, tickets.objetivo(10), "el objetivo sube al maximo pedido");

        tickets.exigir(10, 2);
        assertEquals(7, tickets.objetivo(10), "un objetivo viejo NO rebaja la demanda");
        assertEquals(1, tickets.tamano(), "tres exigencias = una sola entrada");
    }

    @Test
    void soltarDevuelveTrueSoloAlCaerLaUltima() {
        PastorTickets tickets = new PastorTickets();
        tickets.exigir(20, 5);
        tickets.exigir(20, 5);

        assertFalse(tickets.soltar(20), "aun queda una exigencia viva");
        assertEquals(5, tickets.objetivo(20));
        assertEquals(1, tickets.tamano());

        assertTrue(tickets.soltar(20), "la ultima exigencia elimina la clave");
        assertEquals(-1, tickets.objetivo(20));
        assertEquals(0, tickets.tamano());
    }

    @Test
    void soltarClaveInexistenteEsFalsoYNoCreaNada() {
        PastorTickets tickets = new PastorTickets();
        assertFalse(tickets.soltar(99));
        assertEquals(0, tickets.tamano());
        assertFalse(tickets.soltar(99));
    }

    @Test
    void soltarDeMasNoBajaLaCuentaDeOtraExigencia() {
        PastorTickets tickets = new PastorTickets();
        tickets.exigir(21, 4);
        tickets.exigir(21, 4);
        tickets.exigir(21, 6);

        assertFalse(tickets.soltar(21));   // quedan 2
        assertFalse(tickets.soltar(21));   // queda 1
        assertEquals(6, tickets.objetivo(21), "el objetivo sigue siendo el maximo");
        assertTrue(tickets.soltar(21));    // cae la ultima
        assertFalse(tickets.soltar(21), "soltar de mas no inventa claves");
        assertEquals(0, tickets.tamano());
    }

    @Test
    void vivosVaSiempreAscendenteYCopia() {
        PastorTickets tickets = new PastorTickets();
        int n = 200;
        long[] esperadas = new long[n];
        for (int i = 0; i < n; i++) {
            esperadas[i] = i * 13L - 700L;
        }
        int[] orden = new int[n];
        for (int i = 0; i < n; i++) {
            orden[i] = i;
        }
        Random azar = new Random(20261027L);
        for (int i = n - 1; i > 0; i--) {
            int j = azar.nextInt(i + 1);
            int tmp = orden[i];
            orden[i] = orden[j];
            orden[j] = tmp;
        }
        for (int i = 0; i < n; i++) {
            tickets.exigir(esperadas[orden[i]], 1);
        }

        long[] ordenadas = esperadas.clone();
        java.util.Arrays.sort(ordenadas);
        for (int repeticion = 0; repeticion < 25; repeticion++) {
            assertArrayEquals(ordenadas, tickets.vivos(), "vivos() fuera de orden en la rep " + repeticion);
        }

        long[] copia = tickets.vivos();
        copia[0] = 987654321L;
        assertEquals(-1, tickets.objetivo(987654321L), "mutar el snapshot no toca la demanda");
    }

    @Test
    void limpiarNoDejaResiduo() {
        PastorTickets tickets = new PastorTickets();
        tickets.exigir(1, 2);
        tickets.exigir(1, 3);
        tickets.exigir(2, 3);
        tickets.limpiar();
        assertEquals(0, tickets.tamano());
        assertEquals(0, tickets.vivos().length);
        assertEquals(-1, tickets.objetivo(1));
        tickets.exigir(1, 4);
        assertEquals(4, tickets.objetivo(1), "tras limpiar la cuenta arranca de cero");
    }
}