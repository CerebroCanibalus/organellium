// [DELTA] (2026-11-17, noche 8) - Module: neoforge
//
// LA PUERTA DEL EMPAQUETADO DE LA SONDA (docs/plans/luz-calidad.md, §7).
//
// QUE FIJA, Y POR QUE HACIA FALTA:
//
//   1. Que el ALFA de la muestra valga 0xFF en el byte alto, que es lo que escribe el kernel
//      (`covered * 255u`). El espejo de CPU empaquetaba `covered << 24`, o sea 0x01. Resultado: la
//      sonda `[FieldProbe]` dio DESAJUSTE en TODAS las corridas desde P8 (2026-10-21) y el numero
//      parecia "la GPU transporta 2,7x menos", cuando el color coincidia byte a byte en los dos lados.
//      Un desajuste permanente no es un gate: es ruido de fondo que tapa el desajuste de verdad.
//
//   2. Que los dos lados (kernel y sonda) empaqueten en el MISMO orden. El lector de la sonda
//      (`field_probe.csh`) empaqueta `r | g<<8 | b<<16 | a<<24`: si un lado cambia, esto se pone rojo.
//
// ASCII puro. (x_x)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class FieldProbeEmpaquetadoTest {

    private static final Path BAKE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh");
    private static final Path PROBE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_probe/field_probe.csh");
    private static final Path ESPEJO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");

    private static String leer(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /**
     * **EL ALFA ES UN BYTE LLENO.** Es `covered * 255u` en el kernel; en el espejo tiene que ser 0xFF
     * en el byte alto, no 0x01. La diferencia, con 250 muestras, son 3.900 M de la suma del checksum:
     * exactamente el "2,7x" que se estaba persiguiendo como si fuera un bug de transporte.
     */
    @Test
    void elAlfaEsUnByteLlenoYNoUnUno() {
        // [DELTA] LUMINA 2.0 P1: el alfa es el NIVEL (0..15 a 0..255), no la cobertura.
        assertEquals(0xFF000000, OrganelliumField.empaquetaMuestra(0, 0, 0, 15),
                "el nivel 15 tiene que dar 255 en el byte alto (lo que escribe `(maxNivel*255u)/15u`)");
        assertEquals(136, (OrganelliumField.empaquetaMuestra(0, 0, 0, 8) >> 24) & 0xFF,
                "el nivel 8 son 136: la escala del alfa es 255/15 y no un booleano");
        assertEquals(0, OrganelliumField.empaquetaMuestra(0, 0, 0, 0),
                "sin nivel el paquete es cero (la muestra no la manda la caja)");
    }

    /** El orden de los canales es el del lector (`field_probe.csh`) y no se puede mezclar. */
    @Test
    void elOrdenDeLosCanalesEsElDelLector() {
        // un texel de antorcha tipico: (239, 159, 47) cubierto
        int p = OrganelliumField.empaquetaMuestra(239, 159, 47, 15);
        assertEquals(239, p & 0xFF, "rojo en el byte bajo");
        assertEquals(159, (p >> 8) & 0xFF, "verde en el segundo");
        assertEquals(47, (p >> 16) & 0xFF, "azul en el tercero");
        assertEquals(255, (p >> 24) & 0xFF, "alfa (el nivel 15) en el alto");
    }

    /** El kernel escribe el alfa como byte, y el lector lo lee del byte alto: el contrato, textual. */
    @Test
    void elKernelYElLectorDicenLoMismo() throws IOException {
        String kernel = leer(BAKE);
        assertTrue(kernel.contains("(maxNivel * 255u) / 15u"),
                "field_bake.csh tiene que escribir el alfa como el NIVEL escalado: si escribe la"
                        + " cobertura, la composicion lee un nivel falso y el espejo deja de coincidir");
        String lector = leer(PROBE);
        assertTrue(lector.contains("t.r | (t.g << 8) | (t.b << 16) | (t.a << 24)"),
                "field_probe.csh tiene que empaquetar en el orden r | g<<8 | b<<16 | a<<24");
        String espejo = leer(ESPEJO);
        // El literal viejo se CITA en el comentario del fix: se mira solo el CODIGO (sin lineas de
        // comentario), o la puerta se dispararia contra su propia documentacion.
        long enCodigo = java.util.Arrays.stream(espejo.split("\n"))
                .map(String::trim)
                .filter(l -> !l.startsWith("//") && !l.startsWith("*"))
                .filter(l -> l.contains("covered << 24") || l.contains("covered<<24"))
                .count();
        assertEquals(0, enCodigo,
                "el espejo NO puede volver a empaquetar la cobertura como un 1: es el desajuste que"
                        + " dejo la sonda en rojo desde P8 (el campo estaba bien; la vara estaba mal)");
    }
}
