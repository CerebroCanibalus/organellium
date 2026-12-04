// [DELTA] (2026-11-01) - Module: neoforge
//
// LA PUERTA DE LA PROFUNDIDAD EN SITIO (docs/plans/multipass.md, escalon 1b).
//
// QUE COMPRUEBA: la DECISION del escalon 1b (leer la profundidad del mundo sin copiarla).
//
// POR QUE ESTE TEST EXISTE (landmine 72): el lector `!"false".equalsIgnoreCase(...)` trata
// CUALQUIER valor que no sea "false" como ON. Con el "0" que usan el banco y los `.bat`, ese
// lector ENCENDERIA el camino => los dos brazos del A/B correrian el MISMO camino y el banco no
// se enteraria (MEDIDO 31-10: un banco entero invalido). El lector canonico del repo es
// `OrganelliumFlags.getBoolean`.
//
// QUE NO COMPRUEBA (y por que): el render de verdad. Eso lo mide el BANCO (la sonda del frame: las
// copias por frame) y el OJO (el banco no puede juzgar la niebla: landmine 74). Aqui solo se
// comprueba la DECISION, que es la parte que puede fallar en silencio (un flag mal leido = dos
// brazos iguales y un banco que miente).
package team.visceral.organellium.render.fog;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-11-01) La decision del escalon 1b (la profundidad del mundo en sitio).
 */
public class NieblaDepthDirectTest {

    private static final String FLAG = "organellium.fog.depthDirect";

    /**
     * [DELTA] (2026-11-01) Sin el flag, el camino EN SITIO es el DEFECTO (decision del General).
     * El kill-switch es el "-D...=0" explicito.
     */
    @Test
    public void sinElFlagLaProfundidadEnSitioEstaEncendida() {
        String antes = System.getProperty(FLAG);
        try {
            System.clearProperty(FLAG);
            boolean esperado = Niebla.pasActivo() && net.vulkanmod.vulkan.Vulkan.DYNAMIC_RENDERING;
            assertEquals(esperado, NieblaUniforms.depthDirecta(),
                    "sin el flag, el camino en sitio es el DEFECTO (si el motor y dynamic rendering dan)");
        } finally {
            if (antes != null) {
                System.setProperty(FLAG, antes);
            }
        }
    }

    /**
     * [DELTA] (2026-11-01) El "0" del banco NO puede encenderlo (landmine 72: el lector viejo
     * trataba el "0" como ON => los dos brazos del A/B corrian el MISMO camino).
     */
    @Test
    public void elCeroApagaLaProfundidadEnSitio() {
        String antes = System.getProperty(FLAG);
        try {
            System.setProperty(FLAG, "0");
            assertFalse(NieblaUniforms.depthDirecta(),
                    "el \"0\" del banco tiene que APAGAR el camino en sitio (landmine 72)");

            System.setProperty(FLAG, "false");
            assertFalse(NieblaUniforms.depthDirecta(),
                    "\"false\" tambien apaga (es el kill-switch del codigo)");
        } finally {
            if (antes == null) {
                System.clearProperty(FLAG);
            } else {
                System.setProperty(FLAG, antes);
            }
        }
    }

    /**
     * [DELTA] (2026-11-01) Con el flag puesto, la decision depende SOLO del motor y del backend:
     * en la via clasica (sin dynamic rendering) el VkFramebuffer lleva la profundidad => no se
     * puede samplear en sitio => el camino vuelve al de la copia, sin avisar.
     */
    @Test
    public void conElFlagLaDecisionDependeSoloDelMotorYDelBackend() {
        String antes = System.getProperty(FLAG);
        try {
            System.setProperty(FLAG, "1");
            boolean esperado = Niebla.pasActivo() && net.vulkanmod.vulkan.Vulkan.DYNAMIC_RENDERING;
            assertEquals(esperado, NieblaUniforms.depthDirecta(),
                    "con el flag a 1, la decision tiene que ser exactamente \"motor Y dynamic rendering\"");
        } finally {
            if (antes == null) {
                System.clearProperty(FLAG);
            } else {
                System.setProperty(FLAG, antes);
            }
        }
    }

    /**
     * [DELTA] (2026-11-01) El "1" del banco ENCIENDE el camino (el otro fallo del lector viejo:
     * `Boolean.getBoolean` solo acepta "true", asi que con el "1" del banco la sonda quedaba
     * apagada EN SILENCIO).
     */
    @Test
    public void elUnoEnciendeLaProfundidadEnSitio() {
        String antes = System.getProperty(FLAG);
        try {
            System.setProperty(FLAG, "1");
            assertTrue(NieblaUniforms.depthDirecta() || !Niebla.pasActivo(),
                    "el \"1\" del banco tiene que ENCENDER el camino en sitio (si el motor esta)");
        } finally {
            if (antes == null) {
                System.clearProperty(FLAG);
            } else {
                System.setProperty(FLAG, antes);
            }
        }
    }
}
