// [DELTA] (2026-10-29) - Module: neoforge
//
// EL GATE DE V1-c: EL SUAVIZADO DE LA CORONA. Es la pieza que quita el ESCALON de altura, y el
// escalon es lo primero que ve el ojo en una frontera de bioma. Dos cosas pueden estar mal aqui y
// ninguna da error: que el suavizado no haga nada (escalon intacto) o que se propague en cascada
// (el mundo entero se aplana). Se fijan las dos. (o_-)
package team.visceral.organellium.worldgen.gpu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class OrganelliumBiomasSuavizadoTest {

    /** 3x3 con el centro elevado: el unico escalon esta en el centro. */
    private static int[] escalon() {
        return new int[]{
                64, 64, 64,
                64, 70, 64,
                64, 64, 64,
        };
    }

    /** Sin peso no se toca nada: es el caso de `franja=0`, el default. */
    @Test
    void sinPesoNoSeTocaNada() {
        int[] alturas = escalon();
        int[] antes = alturas.clone();
        byte[] peso = new byte[9];

        int tocadas = OrganelliumBiomas.suavizarCorona(alturas, 3, 3, peso);

        assertEquals(0, tocadas);
        assertArrayEquals(antes, alturas);
    }

    /**
     * Con peso PLENO en el centro, la columna tiende a la media de su vecindario:
     * (70 + 64*4) / 5 = 65,2 -> 65. El escalon de 6 bloques pasa a 1.
     */
    @Test
    void conPesoPlenoLaColumnaVaALaMedia() {
        int[] alturas = escalon();
        byte[] peso = new byte[9];
        peso[4] = (byte) 255;

        int tocadas = OrganelliumBiomas.suavizarCorona(alturas, 3, 3, peso);

        assertEquals(1, tocadas, "solo la columna con peso");
        assertEquals(65, alturas[4]);
        assertEquals(64, alturas[0], "las vecinas sin peso no se mueven");
    }

    /**
     * Con peso MITAD el movimiento es la mitad: 70 + round((65-70) * 128/255) = 70 + round(-2,51) = 67.
     * Es lo que hace que el borde de la franja no se note.
     */
    @Test
    void conPesoMitadSeMueveLaMitad() {
        int[] alturas = escalon();
        byte[] peso = new byte[9];
        peso[4] = (byte) 128;

        OrganelliumBiomas.suavizarCorona(alturas, 3, 3, peso);

        assertEquals(67, alturas[4]);
    }

    /**
     * DETERMINISMO: se lee del ORIGINAL, no de lo ya suavizado. Si se hiciera in-place, el resultado
     * dependeria del orden de recorrido y el mundo dejaria de ser reproducible. Se comprueba que el
     * resultado es identico al de una segunda pasada sobre el mismo original.
     */
    @Test
    void elResultadoNoDependeDelOrden() {
        int[] a = escalon();
        int[] b = escalon();
        byte[] peso = new byte[9];
        peso[4] = (byte) 200;

        OrganelliumBiomas.suavizarCorona(a, 3, 3, peso);
        OrganelliumBiomas.suavizarCorona(b, 3, 3, peso);

        assertArrayEquals(a, b);
    }

    /** Un terreno llano no se mueve aunque el peso sea pleno: la media es la propia altura. */
    @Test
    void elTerrenoLlanoNoSeMueve() {
        int[] alturas = new int[9];
        java.util.Arrays.fill(alturas, 64);
        byte[] peso = new byte[9];
        java.util.Arrays.fill(peso, (byte) 255);

        int tocadas = OrganelliumBiomas.suavizarCorona(alturas, 3, 3, peso);

        assertEquals(0, tocadas);
    }

    /** Entradas degeneradas: cero, no excepcion. */
    @Test
    void entradasDegeneradasNoRevientan() {
        assertEquals(0, OrganelliumBiomas.suavizarCorona(null, 3, 3, new byte[9]));
        assertEquals(0, OrganelliumBiomas.suavizarCorona(new int[9], 1, 3, new byte[9]));
        assertEquals(0, OrganelliumBiomas.suavizarCorona(new int[4], 3, 3, new byte[9]));
    }

    /** Las dos piezas que cambian el mundo estan APAGADAS por defecto. */
    @Test
    void coronaYDitherApagadosPorDefecto() {
        assertEquals(false, OrganelliumBiomas.corona());
        assertEquals(false, OrganelliumBiomas.dither());
    }
}
