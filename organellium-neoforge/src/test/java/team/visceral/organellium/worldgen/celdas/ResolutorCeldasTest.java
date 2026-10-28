// [DELTA] (2026-10-28) ADR-0024: puerta del RESOLUTOR DE CELDAS (el oraculo de los tres kernels).
//
// Que se afirma:
//  1. `ofrecerPrimero` = primero gana (mascara de Carvers), aunque el ganador llegue al final.
//  2. `ofrecerUltimo`  = ultimo gana (Polisoma), aunque el ganador llegue al principio.
//  3. `propagar`       = max (Luz) y es CONMUTATIVO: dos ordenes de llamada dan lo mismo.
//  4. La paleta es determinista por orden de celda y las celdas sin candidato quedan en -1.
// Es sin GPU y sin vanilla a proposito: este es el codigo contra el que se probaran los kernels.
package team.visceral.organellium.worldgen.celdas;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import org.junit.jupiter.api.Test;

class ResolutorCeldasTest {

    @Test
    void elPrimeroGanaAunqueLlegueAlFinal() {
        ResolutorCeldas.Seccion s = new ResolutorCeldas.Seccion(4);
        s.ofrecerPrimero(1, 50, 100); // llega antes, orden peor
        s.ofrecerPrimero(1, 10, 200); // llega despues, orden mejor => GANA
        ResolutorCeldas.Resuelta r = s.resolver();
        assertEquals(200, r.paleta()[r.indices()[1]], "gana la clave menor, no la ultima llamada");
        assertEquals(1, r.celdasTocadas());
    }

    @Test
    void elUltimoGanaAunqueLlegueAlPrincipio() {
        ResolutorCeldas.Seccion s = new ResolutorCeldas.Seccion(4);
        s.ofrecerUltimo(2, 90, 7); // llega antes, orden mejor => GANA
        s.ofrecerUltimo(2, 10, 8); // llega despues, orden peor
        ResolutorCeldas.Resuelta r = s.resolver();
        assertEquals(7, r.paleta()[r.indices()[2]], "gana la clave mayor, no la ultima llamada");
    }

    @Test
    void propagateEsConmutativo() {
        ResolutorCeldas.Seccion a = new ResolutorCeldas.Seccion(8);
        a.propagar(3, 4);
        a.propagar(3, 11);
        ResolutorCeldas.Seccion b = new ResolutorCeldas.Seccion(8);
        b.propagar(3, 11);
        b.propagar(3, 4);
        assertEquals(11, a.resolver().paleta()[a.resolver().indices()[3]], "max");
        assertArrayEquals(a.resolver().indices(), b.resolver().indices(), "el orden no cambia nada");
        assertArrayEquals(a.resolver().paleta(), b.resolver().paleta(), "paleta identica");
    }

    @Test
    void lasCeldasSinCandidatoQuedanFuera() {
        ResolutorCeldas.Seccion s = new ResolutorCeldas.Seccion(16);
        s.ofrecerUltimo(5, 1, 42);
        ResolutorCeldas.Resuelta r = s.resolver();
        assertEquals(1, r.celdasTocadas());
        assertEquals(1, r.paleta().length);
        assertEquals(-1, r.indices()[0]);
        assertEquals(-1, r.indices()[15]);
        assertEquals(0, r.indices()[5]);
    }

    @Test
    void laPaletaSeConstruyePorOrdenDeCelda() {
        ResolutorCeldas.Seccion s = new ResolutorCeldas.Seccion(8);
        s.ofrecerUltimo(6, 1, 900);
        s.ofrecerUltimo(2, 1, 100);
        s.ofrecerUltimo(4, 1, 900);
        ResolutorCeldas.Resuelta r = s.resolver();
        assertArrayEquals(new int[]{100, 900}, r.paleta(),
                "primera celda tocada (2) define la paleta: determinista, no depende del orden de oferta");
        assertEquals(0, r.indices()[2]);
        assertEquals(1, r.indices()[4]);
        assertEquals(1, r.indices()[6]);
    }
}