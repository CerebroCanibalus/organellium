// [DELTA] MERMA (2026-12-23) - Module: neoforge
// Gate del enganche con LUMINA: decodifica el empaquetado de `SectionEmitters`
// (u0 = x | y<<4 | z<<8 | nivel<<12) al cuarteto de MERMA (x, z, y, nivel) y fusiona listas
// sin duplicar posiciones (la lista de LUMINA manda en el nivel). (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class MermaLuzLuminaTest {

    @Test
    void elEmpaquetadoDeSectionEmittersSeDecodificaComoElDeLumina() {
        // u0 = x=3, y=5, z=7, nivel=14 en la seccion (2, -1, 4). (o_-)
        int u0 = 3 | (5 << 4) | (7 << 8) | (14 << 12);
        int[] q = MermaLuzLumina.decodificar(2, -1, 4, u0);
        assertNotNull(q);
        assertArrayEquals(new int[]{2 * 16 + 3, 4 * 16 + 7, -1 * 16 + 5, 14}, q,
                "orden de MERMA: x, z, y, nivel");
        assertEquals(4, q.length);
        assertNull(MermaLuzLumina.decodificar(0, 0, 0, 5 | (6 << 4) | (7 << 8)),
                "nivel 0 no es emisor"); // (o_-)
    }

    @Test
    void fusionarNoDuplicaPosicionesYPrefiereLaListaDeLumina() {
        int[] lumina = new int[]{10, 20, 65, 14};
        int[] foto = new int[]{
                10, 20, 65, 8,     // misma posicion: manda LUMINA (nivel 14)
                30, 40, 66, 12
        };
        int[] todo = MermaLuzLumina.fusionar(lumina, foto);
        assertNotNull(todo);
        assertEquals(8, todo.length, "dos posiciones distintas");
        assertArrayEquals(new int[]{10, 20, 65, 14, 30, 40, 66, 12}, todo);
        assertArrayEquals(lumina, MermaLuzLumina.fusionar(lumina, null));
        assertArrayEquals(foto, MermaLuzLumina.fusionar(null, foto));
        assertNull(MermaLuzLumina.fusionar(null, null)); // (o_-)
    }
}
