// [DELTA] (2026-10-28) ADR-0023 s2-bis: puerta de la COBERTURA.
//
// El riesgo que senalo la integracion de P0: una vena toca decenas de celdas de 4096, asi que la
// seccion no esta completa y el `memcpy` borraria el terreno previo. La respuesta es sembrar el
// buffer con el estado que YA tiene la seccion (orden 0) antes de emitir las features.
//
// Que se afirma:
//  1. Sin sembrar, una seccion con una vena NO es completa (el caso que rompe el memcpy).
//  2. Tras sembrar, SI es completa y el memcpy es legal.
//  3. La feature (orden >= 1) pisa el terreno sembrado; el terreno (orden 0) no pisa nada.
//  4. El resultado es el mismo aunque las ofertas lleguen en otro orden (la clave decide).
package team.visceral.organellium.polisoma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class PolisomaCoberturaTest {

    /** Indice de celda de Minecraft: x + 16z + 256y (con coordenadas locales). (o_-) */
    private static int celda(int x, int y, int z) {
        return ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    }

    @Test
    void sinSembrarUnaVenaNoCompletaLaSeccion() {
        PolisomaBuffer b = new PolisomaBuffer();
        b.ofrecer(3, 0, 4, 7, 99); // una sola celda
        List<PolisomaBuffer.SeccionResuelta> r = b.resolver();
        assertEquals(1, r.size());
        assertFalse(r.get(0).completa(),
                "una vena de 1 celda NO puede considerarse seccion completa: el memcpy borraria el resto");
        assertEquals(1, r.get(0).tocadas());
    }

    @Test
    void sembrarDejaLaSeccionCompletaYLaFeaturePisaElTerreno() {
        PolisomaBuffer b = new PolisomaBuffer();
        b.sembrar(0, 0, 0, c -> 1); // terreno: todo piedra (id 1)
        b.ofrecer(3, 0, 4, 7, 99);  // feature (orden 7) en (3,0,4)

        List<PolisomaBuffer.SeccionResuelta> r = b.resolver();
        assertEquals(1, r.size());
        assertTrue(r.get(0).completa(), "tras sembrar, toda seccion es completa: el memcpy es legal");
        assertEquals(PolisomaBuffer.CELDAS_SECCION, r.get(0).tocadas());

        short[] idx = r.get(0).indices();
        int[] paleta = r.get(0).paleta();
        int c = celda(3, 0, 4);
        assertEquals(99, paleta[idx[c]], "la feature pisa el terreno sembrado");
        assertEquals(1, paleta[idx[celda(4, 0, 4)]], "el resto sigue siendo terreno");
    }

    @Test
    void elOrdenDeLlegadaNoCambiaElResultado() {
        PolisomaBuffer a = new PolisomaBuffer();
        a.sembrar(0, 0, 0, c -> 5);
        a.ofrecer(1, 0, 1, 10, 77);
        a.ofrecer(1, 0, 1, 20, 88); // orden mayor => gana esta

        PolisomaBuffer b = new PolisomaBuffer();
        b.ofrecer(1, 0, 1, 20, 88);
        b.sembrar(0, 0, 0, c -> 5);
        b.ofrecer(1, 0, 1, 10, 77);

        int c = celda(1, 0, 1);
        assertEquals(a.resolver().get(0).paleta()[a.resolver().get(0).indices()[c]],
                b.resolver().get(0).paleta()[b.resolver().get(0).indices()[c]],
                "la clave total decide: el orden de llegada no cambia el bloque final");
        assertEquals(88, a.resolver().get(0).paleta()[a.resolver().get(0).indices()[c]],
                "gana el orden mayor");
    }

    @Test
    void sembrarNoTocaOtrasSecciones() {
        PolisomaBuffer b = new PolisomaBuffer();
        b.sembrar(0, 0, 0, c -> 3);
        b.ofrecer(0, 16, 0, 5, 42); // seccion distinta (sy = 1)
        List<PolisomaBuffer.SeccionResuelta> r = b.resolver();
        assertEquals(2, r.size());
        assertTrue(r.get(0).completa(), "la sembrada esta completa");
        assertFalse(r.get(1).completa(), "la que solo tiene una feature, no");
    }
}