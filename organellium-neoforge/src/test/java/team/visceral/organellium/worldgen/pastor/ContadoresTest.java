// [DELTA] (2026-10-27) ADR-0020 / pastoreo-total P1. Gate de los CONTADORES: las diez claves del
// contrato 2.1 salen en resumen(), en UNA sola linea y con su valor vigente (el ledger lee esa
// linea sin grep de mas). Los atomicos son estaticos: cada test deja el valor que encontro. (o_O)
package team.visceral.organellium.worldgen.pastor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ContadoresTest {

    /** Claves del contrato 2.1 tal y como las publica resumen(). (μ_μ) */
    private static final String[] CLAVES = {
            "impulsos", "pasos", "completados", "enVuelo", "sinHolder",
            "sinPermiso", "explosiones", "cicatrices", "ticketsAlta", "reimpulsos"
    };

    @Test
    void resumenTraeTodasLasClavesEnUnaLinea() {
        String linea = PastorContadores.resumen();
        assertFalse(linea.contains("\n") || linea.contains("\r"), "resumen() debe ser UNA linea");
        for (String clave : CLAVES) {
            assertTrue(linea.contains(clave + "="),
                    "falta la clave '" + clave + "' en el resumen: " + linea);
        }
    }

    @Test
    void resumenReflejaElValorVigenteDeCadaContador() {
        AtomicLong[] campos = {
                PastorContadores.IMPULSOS, PastorContadores.PASOS, PastorContadores.COMPLETADOS,
                PastorContadores.EN_VUELO, PastorContadores.SIN_HOLDER, PastorContadores.SIN_PERMISO,
                PastorContadores.EXPLOSIONES, PastorContadores.CICATRICES, PastorContadores.TICKETS_ALTA,
                PastorContadores.REIMPULSOS
        };
        // Delta exacto por contador (los atomicos son estaticos: nunca se asume valor previo). (⌒‿⌒)
        long[] antes = new long[campos.length];
        for (int i = 0; i < campos.length; i++) {
            antes[i] = campos[i].get();
        }
        for (int i = 0; i < campos.length; i++) {
            assertEquals(antes[i] + 1000L + i, campos[i].addAndGet(1000L + i),
                    "el contador '" + CLAVES[i] + "' no cuadra con lo empujado");
        }
        String linea = PastorContadores.resumen();
        for (int i = 0; i < campos.length; i++) {
            assertTrue(linea.contains(CLAVES[i] + "=" + campos[i].get()),
                    "resumen() no publica '" + CLAVES[i] + "=" + campos[i].get() + "': " + linea);
        }
    }

    @Test
    void elOrdenDeLasClavesEsElDelContrato() {
        String linea = PastorContadores.resumen();
        int anterior = -1;
        for (String clave : CLAVES) {
            int pos = linea.indexOf(clave + "=");
            assertTrue(pos > anterior, "la clave '" + clave + "' esta fuera de orden o falta: " + linea);
            anterior = pos;
        }
    }
}