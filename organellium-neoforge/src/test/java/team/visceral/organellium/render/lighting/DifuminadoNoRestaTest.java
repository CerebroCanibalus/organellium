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

    /**
     * **EL DIFUMINADO SOLO SUMA: `max(centro, promedio)` EN CADA CANAL.**
     *
     * <p>[DELTA] LUMINA (2026-11-30) Esta puerta fijaba la aritmetica EXACTA del kernel antiguo
     * (`(centro*4 + va + vb) / 6`). Al pasar el kernel a 1/4/6/4/1 (radio 2, pedido del General) esa
     * cadena desaparece y la puerta se ponia roja por el TEXTO, no por el contrato (landmine 239). Lo
     * que se vigila ahora es el CONTRATO, que es lo que importa: cada canal se queda con el maximo
     * entre el texel y su promedio -el kernel solo puede SUBIR un texel- y no puede aparecer un
     * promedio a secas, que es el que se comia el 56 % del pico del charco (reporte del 19-11).</p>
     */
    @Test
    void cadaCanalConservaSuPropioValorYElDifuminadoSoloSuma() throws Exception {
        String src = Files.readString(BLUR);
        assertTrue(src.contains("uint r = max(centro.r, ("),
                "el canal R tiene que quedarse con el maximo entre el texel y el promedio del kernel");
        assertTrue(src.contains("uint g = max(centro.g, ("), "idem G");
        assertTrue(src.contains("uint bch = max(centro.b, ("), "idem B");
        assertFalse(src.contains("uint r = ("),
                "ese es el promedio pelado que se comia el 56 % del pico: no puede volver");
        assertTrue(src.contains("+ 8u) / 16u)"),
                "el redondeo entero del kernel 1/4/6/4/1 (suma 16) tiene que estar: sin el, el borde"
                        + " baja un escalon por pasada");
    }

    @Test
    void elAlfaSigueCopiandoseSinFiltrar() throws Exception {
        String src = Files.readString(BLUR);
        assertTrue(src.contains("imageStore(dstField, p, uvec4(r, g, bch, centro.a));"),
                "si el alfa se difumina, la autoridad del campo se vuelve fraccionaria y las capas se"
                        + " mezclan en el borde (es el motivo por el que nunca se toco)");
    }
}
