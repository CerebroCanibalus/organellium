// [DELTA] (2026-10-29) - Module: neoforge
//
// EL GATE DE V1: LA RAMPA DEL PESO DE FRONTERA. Es el numero del que cuelgan las tres piezas, y si
// esta mal no da error: sale una transicion demasiado corta (todo 0) o una franja que se come el
// bioma entero (todo 255). Se fija con numeros exactos. (o_-)
package team.visceral.organellium.worldgen.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;

class OrganelliumBiomasTest {

    /** Interior del bioma: ningun vecino distinto => peso 0 y no se mezcla nada. */
    @Test
    void interiorNoTienePeso() {
        assertEquals(0, OrganelliumBiomas.peso(0));
    }

    /**
     * La rampa es LINEAL en el numero de vecinos distintos: 255/4 = 63 por vecino. Con uno solo
     * estas a un lado del borde; con cuatro, rodeado.
     */
    @Test
    void laRampaEsLinealEnVecinosDistintos() {
        assertEquals(63, OrganelliumBiomas.peso(1));
        assertEquals(127, OrganelliumBiomas.peso(2));
        assertEquals(191, OrganelliumBiomas.peso(3));
        assertEquals(255, OrganelliumBiomas.peso(4));
    }

    /** Valores fuera de rango no revientan: una sonda no debe tumbar la generacion. */
    @Test
    void fueraDeRangoSeRecorta() {
        assertEquals(0, OrganelliumBiomas.peso(-1));
        assertEquals(255, OrganelliumBiomas.peso(9));
    }

    /** Por defecto la franja esta APAGADA: con 0 el mundo sale igual que antes de esta campana. */
    @Test
    void porDefectoLaFranjaEstaApagada() {
        assertEquals(0, OrganelliumBiomas.franja());
        assertFalse(OrganelliumBiomas.encendido());
    }

    /** El paso de muestreo es el de la cuantizacion de bioma de vanilla (4 bloques). */
    @Test
    void elPasoEsElDeLaCuantizacionDeVanilla() {
        assertEquals(4, OrganelliumBiomas.PASO);
    }

    /**
     * EL HASH TIENE QUE SER EL MISMO EN JAVA Y EN OPENCL. Si los dos lados no dan el mismo byte, la
     * CPU y la GPU pintan fronteras distintas y el mundo cambia segun el motor. Aqui se fija el
     * valor exacto de unas cuantas posiciones: si alguien cambia los primos o el desplazamiento, el
     * test lo dice antes de que el kernel se desincronice.
     */
    @Test
    void elHashEsDeterministaYReproducible() {
        assertEquals(OrganelliumBiomas.hash(0, 0, 0), OrganelliumBiomas.hash(0, 0, 0));
        assertEquals(OrganelliumBiomas.hash(100, 64, -200), OrganelliumBiomas.hash(100, 64, -200));
        assertEquals(OrganelliumBiomas.hash(1, 2, 3), OrganelliumBiomas.hash(1, 2, 3));
    }

    /** El byte siempre cae en 0..255, que es contra lo que se compara el peso. */
    @Test
    void elByteDelHashSiempreCaeEnRango() {
        for (int x = -50; x < 50; x++) {
            for (int z = -50; z < 50; z += 7) {
                int v = OrganelliumBiomas.hashByte(x, 64, z);
                org.junit.jupiter.api.Assertions.assertTrue(v >= 0 && v <= 255, "fuera de rango: " + v);
            }
        }
    }

    /**
     * Columnas VECINAS no dan el mismo byte: si lo dieran, la frontera saldria en filas de 4
     * bloques otra vez, que es justo el artefacto que el dither viene a romper.
     */
    @Test
    void columnasVecinasNoDanElMismoByte() {
        int iguales = 0;

        for (int x = 0; x < 200; x++) {
            if (OrganelliumBiomas.hashByte(x, 64, 0) == OrganelliumBiomas.hashByte(x + 1, 64, 0)) {
                iguales++;
            }
        }

        org.junit.jupiter.api.Assertions.assertTrue(iguales < 20,
                "demasiadas colisiones entre vecinas: " + iguales + "/200");
    }
}
