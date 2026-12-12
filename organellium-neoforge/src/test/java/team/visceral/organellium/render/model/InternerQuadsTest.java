// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LA PUERTA DEL INTERNADO DE CUADROS HORNEADOS.
//
// Lo que puede romperse en silencio: compartir dos cuadros que NO son iguales (un sprite distinto con
// los mismos vertices, un tinte distinto...) - se veria como una cara con la textura de otra. Se fija
// la IGUALDAD por cada campo del contenido y que el array de vertices compare por contenido, no por
// identidad.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.model;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class InternerQuadsTest {

    @BeforeEach
    void limpio() {
        InternerQuads.reiniciar();
    }

    private static BakedQuad cuadro(int semilla, int tinte, Direction cara, boolean sombra) {
        // Vertices deterministas: mismo contenido para la misma semilla, OTRO array.
        int[] v = new int[32];
        for (int i = 0; i < v.length; i++) {
            v[i] = semilla * 31 + i;
        }
        return new BakedQuad(v, tinte, cara, null, sombra);
    }

    @ParameterizedTest
    @CsvSource({"0,0,NORTH,true", "1,3,SOUTH,false"})
    void elMismoContenidoEsElMismoCuadro(int semilla, int tinte, Direction cara, boolean sombra) {
        BakedQuad a = cuadro(semilla, tinte, cara, sombra);
        BakedQuad b = cuadro(semilla, tinte, cara, sombra);   // array DISTINTO, mismo contenido
        assertNotSame(a.getVertices(), b.getVertices());
        assertSame(InternerQuads.de(a), InternerQuads.de(b));
        assertSame(InternerQuads.de(a), InternerQuads.de(a));
        assertSame(1, InternerQuads.unicos());
    }

    @Test
    void cadaCampoDelContenidoSepara() {
        BakedQuad base = InternerQuads.de(cuadro(7, 0, Direction.NORTH, true));
        assertNotSame(base, InternerQuads.de(cuadro(8, 0, Direction.NORTH, true)));
        assertNotSame(base, InternerQuads.de(cuadro(7, 1, Direction.NORTH, true)));
        assertNotSame(base, InternerQuads.de(cuadro(7, 0, Direction.SOUTH, true)));
        assertNotSame(base, InternerQuads.de(cuadro(7, 0, Direction.NORTH, false)));
        assertSame(5, InternerQuads.unicos());
    }
}
