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
        assertEquals(0, OrganelliumBiomas.FRANJA);
        assertFalse(OrganelliumBiomas.encendido());
    }

    /** El paso de muestreo es el de la cuantizacion de bioma de vanilla (4 bloques). */
    @Test
    void elPasoEsElDeLaCuantizacionDeVanilla() {
        assertEquals(4, OrganelliumBiomas.PASO);
    }
}
