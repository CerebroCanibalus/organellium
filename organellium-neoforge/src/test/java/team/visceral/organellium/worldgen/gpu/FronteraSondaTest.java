// [DELTA] (2026-10-29) - Module: neoforge
//
// EL GATE DE LA SONDA DE FRONTERA, PROBADO SIN CORRER EL JUEGO.
//
// `FronteraSonda.contar` es puro a proposito: si el contaje viviera dentro del log, este gate
// exigiria una corrida y una bandera encendida, o sea que la sonda podria estar mal y nadie se
// enteraria hasta que la campana de visuales midiera basura. Aqui se fijan los tres casos que
// importan (llano, escalon, columna sin corona) con numeros exactos. (o_-)
package team.visceral.organellium.worldgen.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class FronteraSondaTest {

    /** Llano: 4x4 columnas a la misma altura. 12 pares en x + 12 en z, ninguno salta. */
    @Test
    void llano_noTieneSaltos() {
        int[] alturas = new int[16];
        java.util.Arrays.fill(alturas, 64);

        FronteraSonda.Contaje c = FronteraSonda.contar(alturas, 4, 4);

        assertEquals(24, c.pares());
        assertEquals(0, c.saltos());
        assertEquals(0, c.maxSalto());
        assertEquals(0, c.sinCorona());
        assertEquals(0.0d, c.pct());
    }

    /**
     * Una columna elevada 6 bloques genera CUATRO saltos: los dos suyos (+x, +z) y los dos de sus
     * vecinas inferiores que la miran a ella. Es la cuenta correcta de "aristas de la frontera",
     * no de columnas: una columna sola en mitad de la llanura tiene 4 aristas.
     */
    @Test
    void unaColumnaElevadaCuentaSusCuatroAristas() {
        int[] alturas = new int[16];
        java.util.Arrays.fill(alturas, 64);
        alturas[1 + 4 * 1] = 70;   // (x=1, z=1)

        FronteraSonda.Contaje c = FronteraSonda.contar(alturas, 4, 4);

        assertEquals(24, c.pares());
        assertEquals(4, c.saltos());
        assertEquals(6, c.maxSalto());
        assertEquals(0, c.sinCorona());
        assertEquals(4.0d * 100.0d / 24.0d, c.pct(), 1e-9);
    }

    /**
     * Un escalon de UN bloque NO cuenta: el criterio es "> 1" porque un escalon de 1 es
     * indistinguible de la rugosidad normal del terreno. Si esto cambia, la franja se llenaria de
     * columnas que no son frontera.
     */
    @Test
    void unBloqueDeEscalonNoCuenta() {
        int[] alturas = new int[16];
        java.util.Arrays.fill(alturas, 64);
        alturas[1 + 4 * 1] = 65;

        FronteraSonda.Contaje c = FronteraSonda.contar(alturas, 4, 4);

        assertEquals(24, c.pares());
        assertEquals(0, c.saltos());
        assertEquals(1, c.maxSalto());
    }

    /**
     * Una columna sin corona (-1) no es comparable: se cuenta aparte y desaparecen sus 4 aristas
     * (2 suyas + 2 de sus vecinas). Si no se hiciera asi, un -1 restado de una altura daria un
     * salto gigante y falso.
     */
    @Test
    void columnaSinCorona_noComparaYSusAristasDesaparecen() {
        int[] alturas = new int[16];
        java.util.Arrays.fill(alturas, 64);
        alturas[2 + 4 * 2] = -1;   // (x=2, z=2)

        FronteraSonda.Contaje c = FronteraSonda.contar(alturas, 4, 4);

        assertEquals(20, c.pares());
        assertEquals(0, c.saltos());
        assertEquals(1, c.sinCorona());
    }

    /** Entradas degeneradas: cero, no excepcion. Una sonda no debe tumbar la generacion. */
    @Test
    void entradasDegeneradasDevuelvenCero() {
        assertEquals(0, FronteraSonda.contar(null, 4, 4).pares());
        assertEquals(0, FronteraSonda.contar(new int[16], 1, 4).pares());
        assertEquals(0, FronteraSonda.contar(new int[4], 4, 4).pares());
    }
}
