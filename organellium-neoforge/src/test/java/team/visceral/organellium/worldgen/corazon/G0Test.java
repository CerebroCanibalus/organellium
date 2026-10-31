// [DELTA] (2026-10-30, G0) - Module: neoforge
//
// EL CONTRATO DE LA SONDA G0: con la bandera APAGADA no se lee el reloj ni se acumula nada, y el
// resumen dice `g0=off` (para que la linea del coral conteste "que corrio", L17). Es lo unico que
// se puede afirmar en un JVM de test, donde la bandera esta apagada por defecto; el camino
// encendido lo mide el banco, no un test. (o_-)
package team.visceral.organellium.worldgen.corazon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import org.junit.jupiter.api.Test;

class G0Test {

    /** Con la bandera apagada el resumen NO se calla: dice que no midio (L17). (o_-) */
    @Test
    void apagadaDiceQueNoMide() {
        assumeFalse(G0.ON, "la bandera esta encendida: el contrato OFF no aplica");
        assertEquals("g0=off", G0.resumen());
    }

    /**
     * La garantia de coste cero: `t0()` devuelve 0 y NO llama a `System.nanoTime()`. Un 0 es
     * justo la marca que `marcar` rechaza, asi que un tramo "abierto" con la bandera apagada no
     * puede acumular. (o_-)
     */
    @Test
    void apagadaNoLeeElReloj() {
        assumeFalse(G0.ON, "la bandera esta encendida: el contrato OFF no aplica");
        assertEquals(0L, G0.t0());
    }

    /** `marcar` con un `t0` de 0 (bandera apagada) es inerte: el resumen no cambia. (o_-) */
    @Test
    void marcarConCeroNoAcumula() {
        assumeFalse(G0.ON, "la bandera esta encendida: el contrato OFF no aplica");
        G0.marcar("servir", 0L);
        G0.marcar("volcar", 0L);
        assertEquals("g0=off", G0.resumen());
    }

    /**
     * `publicar` no puede tumbar la generacion: se le llama desde el camino caliente del enganche
     * y un fallo aqui se llevaria por delante el chunk. Con la bandera apagada es inerte. (o_-)
     */
    @Test
    void publicarNoRevienta() {
        assumeFalse(G0.ON, "la bandera esta encendida: el contrato OFF no aplica");
        G0.publicar(0L);
        G0.publicar(64L);
        G0.publicar(-1L);
        assertNotNull(G0.resumen());
        assertTrue(G0.resumen().startsWith("g0="));
    }
}
