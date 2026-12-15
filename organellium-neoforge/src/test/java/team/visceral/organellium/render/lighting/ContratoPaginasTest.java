// [DELTA] S1 del atlas disperso (2026-12-15): LA PUERTA DEL CONTRATO DE PAGINAS.
//
// QUE VIGILA: que el mapa slot -> paginas sea el del atlas real (tile 256x16 de 16 por fila,
// pagina 128x128) y que una pagina solo vuelva a CERO cuando NINGUNO de los 8 slots que la
// comparten la reclama. Si esto se rompe, el atlas disperso ata una pagina compartida y la
// escribe: todos sus alias cambian a la vez (el defecto clasico del copy-on-write). (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ContratoPaginasTest {

    /** Los numeros REALES medidos: 8000 slots, 16 tiles por fila, tile 256x16, pagina 128x128. */
    private static ContratoPaginas nuevo() {
        return new ContratoPaginas(8000, 16, 256, 16, 128, 128);
    }

    @ParameterizedTest
    @CsvSource({
            // slot, px0, px1, py
            "0,      0, 1, 0",     // primer tile
            "16,     0, 1, 0",     // mismo par de paginas: 8 tiles comparten fila de pagina
            "128,    0, 1, 1",     // 8 filas de tile mas abajo: pagina siguiente
            "17,     2, 3, 0",     // columna de tile siguiente
            "7999,  30, 31, 62",    // ultimo slot: ultima fila de pagina
    })
    void elSlotCaeEnSusPaginas(int slot, int px0, int px1, int py) {
        ContratoPaginas c = nuevo();
        assertEquals(px0, c.paginaX(slot, 0));
        assertEquals(px1, c.paginaX(slot, 1));
        assertEquals(py, c.paginaY(slot));
        assertEquals(py * 32 + px1, c.paginaId(slot, 1));
    }

    @Test
    void ochoSlotsDeLaMismaColumnaCompartenDosPaginas() {
        ContratoPaginas c = nuevo();
        int nuevas = 0;
        for (int k = 0; k < 8; k++) {
            nuevas += c.reclamar(k * 16);
        }
        assertEquals(2, nuevas, "los 8 slots de la columna se atan UNA vez");
        assertEquals(2, c.privadas());
        // Se liberan 7: la pagina sigue privada para el que queda.
        int liberadas = 0;
        for (int k = 0; k < 7; k++) {
            liberadas += c.soltar(k * 16);
        }
        assertEquals(0, liberadas);
        assertEquals(2, c.privadas());
        // El ultimo: vuelve a CERO.
        assertEquals(2, c.soltar(7 * 16));
        assertEquals(0, c.privadas());
    }

    @Test
    void elReclamoEsIdempotenteYLasPaginasAjenasNoSeTocan() {
        ContratoPaginas c = nuevo();
        assertEquals(2, c.reclamar(0));
        assertEquals(0, c.reclamar(0), "reclamar dos veces no puede pedir dos paginas");
        assertEquals(2, c.reclamar(128), "otra fila de pagina: otras dos paginas");
        assertEquals(4, c.privadas());
        assertEquals(2, c.soltar(0));
        assertEquals(2, c.privadas());
        assertEquals(0, c.soltar(0));
        assertEquals(2, c.soltar(128));
        assertEquals(0, c.privadas());
    }
}
