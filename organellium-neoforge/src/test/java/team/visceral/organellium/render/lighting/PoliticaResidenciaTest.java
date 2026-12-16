// [DELTA] F2 del rediseno del atlas (2026-12-16): LA PUERTA DE LA POLITICA DE RESIDENCIA.
//
// QUE VIGILA: que la victima del desalojo nunca sea algo que se ve ni algo que se va a re-hornear
// (la corrida `vista1` demostro que soltar eso no baja el residente), y que entre candidatas
// gane la mas lejana.
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class PoliticaResidenciaTest {

    private static final int SLOTS = 8;

    @Test
    void laVictimaEsLoMasLejanoFueraDeVistaYNoPendiente() {
        boolean[] reclamado = {true, true, true, true, true, false, true, true};
        boolean[] pendiente = {false, false, true, false, false, false, false, false};
        boolean[] enVista = {false, true, false, false, true, false, false, false};
        int[] distancia = {10, 99, 50, 40, 80, 70, 20, 5};
        // 0: fuera de vista, 10 | 1: en vista (no) | 2: pendiente (no) | 3: fuera, 40
        // 4: en vista (no) | 5: no reclamado (no) | 6: fuera, 20 | 7: fuera, 5
        assertEquals(3, PoliticaResidencia.victima(reclamado, pendiente, enVista, distancia, SLOTS));
    }

    @Test
    void siTodoSeVeONoHayReclamoNoHayVictima() {
        boolean[] reclamado = {true, true};
        boolean[] pendiente = {false, false};
        boolean[] enVista = {true, true};
        int[] distancia = {5, 6};
        assertEquals(-1, PoliticaResidencia.victima(reclamado, pendiente, enVista, distancia, 2));

        boolean[] nada = {false, false};
        assertEquals(-1, PoliticaResidencia.victima(nada, pendiente, enVista, distancia, 2));
    }

    @Test
    void unPendienteNoSeDesalojaAunqueSeaLoMasLejano() {
        boolean[] reclamado = {true, true};
        boolean[] pendiente = {true, false};
        boolean[] enVista = {false, false};
        int[] distancia = {100, 1};
        assertEquals(1, PoliticaResidencia.victima(reclamado, pendiente, enVista, distancia, 2));
    }

    @Test
    void laCapacidadCuentaLasDosPaginasPorSlot() {
        // 2016 paginas / 2 * 8 slots = 8064 slots utiles (la caja tiene 8000).
        assertEquals(8064, PoliticaResidencia.capacidadEnSlots(2016, 8));
        assertEquals(0, PoliticaResidencia.capacidadEnSlots(1, 8));
    }
}
