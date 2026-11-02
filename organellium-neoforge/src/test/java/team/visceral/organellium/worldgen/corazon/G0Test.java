// [DELTA] (2026-10-30, G0) - Module: neoforge
//
// EL CONTRATO DE LA SONDA G0: con la bandera APAGADA no se lee el reloj ni se acumula nada, y el
// resumen dice `g0=off` (para que la linea del coral conteste "que corrio", L17). Es lo unico que
// se puede afirmar en un JVM de test, donde la bandera esta apagada por defecto; el camino
// encendido lo mide el banco, no un test. (o_-)
package team.visceral.organellium.worldgen.corazon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    /** [DELTA] (2026-11-01) La ESPERA tambien es inerte con la bandera apagada. (o_-) */
    @Test
    void marcarEsperaConCeroNoAcumula() {
        assumeFalse(G0.ON, "la bandera esta encendida: el contrato OFF no aplica");
        G0.marcarEspera("esperaDrenes", 0L);
        G0.marcarEspera("esperaCuadro", 0L);
        assertEquals("g0=off", G0.resumen());
    }

    /**
     * [DELTA] (2026-11-01) EL CONTRATO DE LA LINEA, que es lo que leen los scripts del banco.
     *
     * <p>Tres cosas se fijan aqui y las tres han costado o pueden costar una corrida:
     * <ul>
     *   <li><b>el punto decimal</b>: en un Windows en espanol `%.2f` pone COMA y la linea deja de
     *       ser parseable (landmine del idioma) =&gt; `Locale.ROOT`;</li>
     *   <li><b>el orden</b> `nombre=<ms>/<llamadas>`, sin `llamadas=` repetido (el formato viejo
     *       decia el mismo numero dos veces y engordaba la linea);</li>
     *   <li><b>la etiqueta del grupo</b>: `trabajo[...]` y `espera[...]` son cosas distintas (L1);
     *       leer una espera como trabajo manda a optimizar el sitio equivocado. (o_O)</li>
     * </ul>
     */
    @Test
    void elFormatoDeUnaEntradaEsElQueSeParsea() {
        assertEquals("servir=342.09/38", G0.formatear("servir", 342.0876, 38L));
        assertEquals("esperaDrenes=0.00/1", G0.formatear("esperaDrenes", 0.0, 1L));
        assertEquals("rinon=1234.50/7", G0.formatear("rinon", 1234.5, 7L));
        // Sin separador de miles y sin coma decimal: el `,` es de otro idioma y rompe el split.
        assertFalse(G0.formatear("rinon", 1234.5, 7L).contains(","),
                "el separador decimal TIENE que ser el punto (Locale.ROOT)");
    }
}
