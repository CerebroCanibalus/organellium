// [DELTA] LUMINA 2.0 (2026-11-19) - Module: neoforge
//
// LA PUERTA DEL DIFUMINADO: NO PUEDE RESTAR AL PICO.
//
// POR QUE EXISTE (el numero que lo delato): el kernel es 4/1/1 por pasada y son DOS pasadas, asi que un
// pico aislado -una muestra brillante con las vecinas casi apagadas: el centro del charco de una antorcha,
// la superficie de un charco de lava- llega al vertex con 0,667 * 0,667 = 0,444, o sea un -56 %, y repartido
// en dos bloques. Eso es el "cerca del bloque antes iluminaba bastante mas; ahora es mas uniforme" del
// reporte de juego del 19-11. `max(centro, difuminado)` conserva el texel y deja que el difuminado solo
// ANADA en los vecinos, que es lo unico que hace falta para ablandar el borde de la sombra.
//
// El defecto vive en el orden de las lecturas dentro de un compute, sin GPU en el flujo de verificacion:
// la puerta fija el CONTRATO en el fuente y el SPIR-V lo compila `FieldShadersCompileTest`.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class DifuminadoNoRestaTest {

    private static final Path BLUR = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_blur/field_blur.csh");

    @Test
    void cadaCanalConservaSuPropioValorYElDifuminadoSoloSuma() throws Exception {
        String src = Files.readString(BLUR);
        assertTrue(src.contains("uint r = max(centro.r, (centro.r * 4u + va.r + vb.r) / 6u);"),
                "el canal R tiene que quedarse con el maximo entre el texel y el promedio 4/1/1");
        assertTrue(src.contains("uint g = max(centro.g, (centro.g * 4u + va.g + vb.g) / 6u);"),
                "idem G");
        assertTrue(src.contains("uint bch = max(centro.b, (centro.b * 4u + va.b + vb.b) / 6u);"),
                "idem B");
        assertFalse(src.contains("uint r = (centro.r * 4u + va.r + vb.r) / 6u;"),
                "ese es el promedio que se comia el 56 % del pico: no puede volver");
    }

    @Test
    void elAlfaSigueCopiandoseSinFiltrar() throws Exception {
        String src = Files.readString(BLUR);
        assertTrue(src.contains("imageStore(dstField, p, uvec4(r, g, bch, centro.a));"),
                "si el alfa se difumina, la autoridad del campo se vuelve fraccionaria y las capas se"
                        + " mezclan en el borde (es el motivo por el que nunca se toco)");
    }
}
