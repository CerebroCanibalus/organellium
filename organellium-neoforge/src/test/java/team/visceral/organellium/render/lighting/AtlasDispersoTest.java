// [DELTA] S0-bis del plan `atlas-disperso.md`: LA PUERTA DE LA DECISION POR APARATO.
//
// QUE VIGILA: que el atlas disperso lo encienda el SOPORTE CONSULTADO del aparato (y no una
// lista fija de dispositivos, que envejece con los drivers), que `auto` exija ceros garantizados
// en lecturas no residentes, y que un formato no soportado no lo encienda ni con `on` a mano.
// La consulta real (vkGetPhysicalDeviceSparseImageFormatProperties) NO se puede correr en JUnit
// (no hay device): su resultado se fija como entrada de `decide`, que es pura. (o_-)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class AtlasDispersoTest {

    @ParameterizedTest
    @CsvSource({
            "'',        auto",
            "auto,      auto",
            "ON,        on",
            "' true ',  on",
            "1,         on",
            "si,        on",
            "off,       off",
            "FALSE,     off",
            "0,         off",
            "basura,    auto",
    })
    void elModoSeNormaliza(String pedido, String esperado) {
        assertEquals(esperado, AtlasDisperso.modo(pedido));
    }

    @ParameterizedTest
    @CsvSource({
            // modo, soportado, estricta, se enciende
            "auto, true,  true,  true",
            "auto, true,  false, false",   // auto exige ceros garantizados en lecturas no residentes
            "on,   true,  false, true",    // on es el brazo manual: lo acepta
            "off,  true,  true,  false",
            "auto, false, true,  false",   // sin soporte del FORMATO nada lo enciende
            "on,   false, true,  false",
    })
    void laDecisionEsElModoConElSoporteDelAparato(String modo, boolean soportado, boolean estricta,
                                                 boolean esperado) {
        assertEquals(esperado, AtlasDisperso.decide(modo, soportado, estricta));
    }

    @Test
    void sinDeviceLaDecisionEsOffYNoRompe() {
        // JUnit no tiene Vulkan: DeviceManager.physicalDevice es null. La decision sale OFF sin
        // tocar natives, y sin soporte no hay nada que cachear (el device llegara despues). (o_-)
        assertNull(AtlasDisperso.decision().soporte());
        assertFalse(AtlasDisperso.activo());
    }
}
