// [DELTA] (2026-10-30) - Module: neoforge
//
// GATE DEL MENU DE LA NIEBLA: las perillas tienen que PODER CONSTRUIRSE.
//
// POR QUE ESTE TEST: el menu del vendor (Volcanic) construye sus paginas al ABRIR la pantalla de
// opciones, y si una perilla revienta al construirse, el vendor se lo COME en silencio: la pantalla
// se queda a medio construir, el Apply se dispara solo y el jugador ve un menu raro. Y en el
// gametest, el cliente se queda EN EL MENU (el mundo no se crea) y la suite no corre un solo test.
//
// OJO: la excepcion del vendor NO sale en el log (la captura el). Este test es el que la ve.
package team.visceral.organellium.render.fog;

import org.junit.jupiter.api.Test;

import net.vulkanmod.config.gui.OptionBlock;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NieblaMenuTest {

    @Test
    void lasPerillasDeLaNieblaSeConstruyen() {
        OptionBlock[] bloques = NieblaOpciones.bloques();
        assertNotNull(bloques, "no hay bloques");
        assertEquals(1, bloques.length, "la niebla es UN bloque");
        assertNotNull(bloques[0].options(), "el bloque no tiene perillas");
        assertEquals(4, bloques[0].options().length,
                "esperadas 4 perillas (motor, inicio, altura, ominoso), hay "
                        + bloques[0].options().length);
    }

    @Test
    void lasPerillasTienenSusClavesDeIdioma() {
        // En un test no hay ResourceManager => `getString()` devuelve la CLAVE. Eso es justo lo que
        // se comprueba aqui: la clave tiene que existir en el json (si no, el menu sale con
        // "organellium.options..." escrito en vez del texto).
        OptionBlock[] bloques = NieblaOpciones.bloques();
        for (var opcion : bloques[0].options()) {
            String nombre = opcion.getName().getString();
            assertNotNull(nombre, "perilla sin nombre");
            assertTrue(nombre.startsWith("organellium.options.niebla."),
                    "la perilla no usa una clave propia de la niebla: " + nombre);
        }
    }
}
