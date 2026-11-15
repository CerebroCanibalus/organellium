// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DEL DIFUMINADO DEL COMPOSITO (`field_blur.csh`).
//
// POR QUE EXISTE: este pase es el unico que MODIFICA el composito en sitio (B -> T -> B), y es donde
// viven los dos fallos que ya han pasado o casi pasan:
//   1. si no respeta la mascara del splat, difumina tiles que el splat NO recompuso y el suavizado se
//      ACUMULA frame a frame (la luz se desparrama sola, sin un solo error);
//   2. si tocase el alfa, rompe la cobertura del near tier (que es la marca de autoridad del far tier).
//
// Y fija la politica nueva: el radio del difuminado sale de la ENERGIA de la muestra (contact
// hardening por energia; ver `docs/plans/luz-profundidad.md`). Un cambio de constantes que la deje en
// un radio fijo devuelve las sombras "de plastico" y nadie se entera mirando el codigo.
//
// Es un gate de TEXTO a proposito: el shader no se puede ejecutar en JUnit (hace falta device), y lo
// que se rompe aqui son cosas que un compilador acepta encantado.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class FieldBlurRadioTest {

    private static final Path KERNEL = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_blur/field_blur.csh");

    private static String kernel() throws Exception {
        assertTrue(Files.exists(KERNEL), "no existe " + KERNEL);
        return Files.readString(KERNEL);
    }

    @Test
    void respetaLaMascaraDelSplatParaNoAcumular() throws Exception {
        String k = kernel();
        assertTrue(k.contains("pc.mask[slot >> 5] & (1u << (slot & 31u))"),
                "el blur tiene que saltarse los tiles que el splat no recompuso: sin eso el suavizado "
                        + "se acumula sobre si mismo cada frame");
        assertTrue(k.contains("slot = tileY * TILES_PER_ROW + tileX"),
                "el tile tiene que salir de las coordenadas del texel: el bit del splat es el MISMO slot");
    }

    @Test
    void elRadioSaleDeLaEnergiaYNoEsFijo() throws Exception {
        String k = kernel();
        assertTrue(k.contains("uint energia = max(centro.r, max(centro.g, centro.b))"),
                "el radio tiene que depender de la energia de la muestra (contact hardening)");
        assertTrue(k.contains("int radio = (energia >= 200u) ? 1 : ((energia >= 96u) ? 2 : 3)"),
                "la politica del radio: 1 pegado a la luz, hasta 3 en la penumbra");
        assertTrue(k.contains("max(lx - radio, 0)") && k.contains("min(lx + radio, LATTICE - 1)"),
                "la pasada horizontal tiene que usar el RADIO (recortado a la fila), no un 1 fijo");
        assertTrue(k.contains("max(remY - radio, 0)") && k.contains("min(remY + radio, TILE_H - 1)"),
                "la pasada vertical tiene que usar el RADIO (recortado al tile), no un 1 fijo");
    }

    @Test
    void elAlfaNoSeFiltra() throws Exception {
        String k = kernel();
        assertTrue(k.contains("uvec4(r, g, bch, centro.a)"),
                "el alfa (cobertura del near tier) se COPIA del centro: filtrarlo dejaria al far tier "
                        + "hablando donde no debe");
    }
}
