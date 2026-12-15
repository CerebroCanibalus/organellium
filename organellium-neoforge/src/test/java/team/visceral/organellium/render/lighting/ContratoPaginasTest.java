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
            "7,      0, 1, 0",     // su companero de pagina: 8 CONSECUTIVOS comparten pagina
            "8,      2, 3, 0",     // grupo siguiente: otra columna de tile
            "16,     4, 5, 0",     // y otra
            "128,    0, 1, 1",     // 16 grupos mas: fila de pagina siguiente
            "7999,  14, 15, 62",    // ultimo slot: ultima fila de pagina
    })
    void elSlotCaeEnSusPaginas(int slot, int px0, int px1, int py) {
        ContratoPaginas c = nuevo();
        assertEquals(px0, c.paginaX(slot, 0));
        assertEquals(px1, c.paginaX(slot, 1));
        assertEquals(py, c.paginaY(slot));
        assertEquals(py * 32 + px1, c.paginaId(slot, 1));
    }

    @Test
    void ochoSlotsConsecutivosCompartenDosPaginas() {
        ContratoPaginas c = nuevo();
        int nuevas = 0;
        for (int k = 0; k < 8; k++) {
            nuevas += c.reclamar(k);
        }
        assertEquals(2, nuevas, "los 8 slots consecutivos se atan UNA vez");
        assertEquals(2, c.privadas());
        // Se liberan 7: la pagina sigue privada para el que queda.
        int liberadas = 0;
        for (int k = 0; k < 7; k++) {
            liberadas += c.soltar(k);
        }
        assertEquals(0, liberadas);
        assertEquals(2, c.privadas());
        // El ultimo: vuelve a CERO.
        assertEquals(2, c.soltar(7));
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
