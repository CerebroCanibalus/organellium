// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DE "FUERA DEL MUNDO ES UN DATO": EL CORTE DEL CHURN DE LA ENTRADA.
//
// EL DEFECTO QUE LA CREA (medido el 02-12 con el instrumento `[tiron]`): al entrar al mundo el campo
// publicaba `reintentosGrilla=489.557` en 30 s y 4-8 ms por frame de barrido. La respuesta de "no hay
// rejilla" mezclaba DOS cosas:
//   - el chunk de esa columna no ha llegado   => hay que esperar (llegara);
//   - la seccion esta FUERA de la altura del mundo (arriba de 320, abajo de -64) => aire por
//     definicion, y no va a contestar NUNCA.
// Las dos se reintentaban igual. La de fuera se declara VACIA Y LISTA: rejilla a cero, sello puesto,
// bit de ocupacion certificado, hash de ceros y lista de emisores vacia con su hash. Asi el cache de
// disco puede contestar por ella (antes era "no lo se" para siempre) y el barrido no la vuelve a mirar.
//
// LO QUE NO SE PUEDE VOLVER A ROMPER:
//   1. fuera del mundo MANDA sobre "no hay chunk" (una seccion fuera del mundo tampoco tiene chunk);
//   2. "fuera del mundo" se trata como DATO en los dos barridos (rejilla y emisores), no como duda;
//   3. el motivo del reintento se publica desglosado (`reintentosGrilla=` / `fueraMundo=`).
//
// ASCII puro. (^_^)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class FueraDelMundoTest {

    private static final Path OCUPACION = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/VoxelOccupancy.java");
    private static final Path BUFFER = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/VoxelOccupancyBuffer.java");
    private static final Path EMISORES = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/SectionEmitters.java");

    /**
     * **FUERA DEL MUNDO MANDA, AUNQUE TAMPOCO HAYA CHUNK.** Es el unico orden que corta el churn: al
     * reves, la seccion cae en "esperar" y se reintenta para siempre. (x_x)
     */
    @Test
    void fueraDelMundoMandaSobreElChunk() {
        assertEquals(VoxelOccupancy.REJILLA_FUERA, VoxelOccupancy.estadoRejilla(true, false),
                "fuera del mundo y sin seccion => FUERA (no 'sin chunk')");
        assertEquals(VoxelOccupancy.REJILLA_FUERA, VoxelOccupancy.estadoRejilla(true, true),
                "fuera del mundo manda incluso si hubiera seccion");
        assertEquals(VoxelOccupancy.REJILLA_SIN_CHUNK, VoxelOccupancy.estadoRejilla(false, false),
                "dentro del mundo y sin seccion => esperar el chunk");
        assertEquals(VoxelOccupancy.REJILLA_DATO, VoxelOccupancy.estadoRejilla(false, true),
                "dentro del mundo y con seccion => dato");
    }

    /**
     * **LOS DOS BARRIDOS LO TRATAN COMO DATO.** Si uno de los dos lo dejara como duda, su mitad del
     * churn seguiria ahi (es la leccion de la landmine 260: la mitad del almacen se arreglo y la otra
     * mitad no).
     */
    @Test
    void losDosBarridosLoTartanComoDato() throws Exception {
        String rejilla = leer(BUFFER);
        assertTrue(rejilla.contains("estadoRejilla != VoxelOccupancy.REJILLA_SIN_CHUNK"),
                "la rejilla tiene que sellar/certificar cuando NO es 'sin chunk' (o sea tambien FUERA)");
        assertTrue(rejilla.contains("VoxelOccupancy.REJILLA_FUERA"),
                "y contar el motivo aparte (`fueraDelMundo`)");

        String emisores = leer(EMISORES);
        int fuera = emisores.indexOf("if (section == null && fueraDelMundo)");
        int duda = emisores.indexOf("if (section == null) {");
        assertTrue(fuera > 0, "falta la rama definitiva de emisores para una seccion fuera del mundo");
        assertTrue(duda > fuera, "la rama definitiva va ANTES de la duda (que encola el reintento)");
        String rama = emisores.substring(fuera, duda);
        assertTrue(rama.contains("slotStamp[rslot] = sectionStamp(sx, sy, sz)"),
                "una seccion fuera del mundo SI se sella (si no, el barrido la repite para siempre)");
        assertTrue(rama.contains("ValidezSlots.marcar(rslot, ValidezSlots.BIT_EMISORES)"),
                "y se certifica 'sin emisores' (es un dato: ahi no hay nada)");
        assertFalse(rama.contains("pushRetry("),
                "y NO se encola para reintento: no hay chunk que esperar");
    }

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }
}
