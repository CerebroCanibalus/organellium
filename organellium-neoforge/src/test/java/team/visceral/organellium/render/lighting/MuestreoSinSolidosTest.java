// [DELTA] LUMINA (2026-11-30): EL GATE DEL MUESTREO QUE NO SE COME LOS BLOQUES SOLIDOS.
//
// QUE VIGILA (landmine 254): el horneado SI escribe luz en un voxel SOLIDO (el march termina un
// bloque antes del destino, asi que un bloque no se sombrea a si mismo) y la interpolacion esta
// centrada (`rel - 0.5`), asi que el vertice de la cara de ARRIBA de un suelo cae en el bloque
// SOLIDO. Sin la regla, una losa de UN bloque con una antorcha debajo pinta su cara de arriba con
// la luz de la cueva: MEDIDO en `fantasma10` (`y=219` PIEDRA `luma=0,17759`; `y=220` aire `luma=0`)
// y en la foto `techo-fino` (charco de 94/255 sobre fondo 33). Es el "luces donde no hay fuentes".
//
// POR QUE ES UN GATE Y NO UNA CURIOSIDAD: el defecto se ve como "una luz rara", no como un error;
// el arreglo es un `#ifdef` que cualquiera puede dejar de propagar a UNO de los cuatro shaders del
// terreno y entonces la luz cambiaria segun el camino que se dibuja (el mismo defecto que la
// landmine 239 con las entidades). (x_x)
//
// ASCII puro.

package team.visceral.organellium.render.lighting;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MuestreoSinSolidosTest {

    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");

    /** Los CUATRO shaders del terreno. Si uno no activa la regla, la luz cambia segun el camino. */
    private static final Path[] TERRENO = {
        Path.of("src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh"),
        Path.of("src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.fsh"),
        Path.of("src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh"),
        Path.of("src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.fsh"),
    };

    private static String sinComentarios(Path p) throws IOException {
        assertTrue(Files.exists(p), "no existe " + p);
        return Files.readString(p, StandardCharsets.UTF_8).replaceAll("(?m)//.*$", "");
    }

    /**
     * La regla vive en el include: un corner SOLIDO no se lee y el peso que queda se renormaliza.
     * Si se quita el `continue`, el vertice vuelve a leer la luz del bloque solido. (o_-)
     */
    @Test
    void elIncludeSaltaLosCornersSolidos() throws IOException {
        String src = sinComentarios(INCLUDE);
        assertTrue(src.contains("orgBloqueSolidoEn"), "falta el predicado del bloque solido");
        assertTrue(src.contains("#ifdef ORG_SAMPLING_SALTA_SOLIDOS"),
                "la regla tiene que estar guardada por el define (los demas shaders no bindean Sampler5)");
        assertTrue(src.contains("if (orgBloqueSolidoEn(cornerBlock))") && src.contains("continue;"),
                "el corner solido se SALTA (sin el, se vuelve a leer la luz del bloque)");
        assertTrue(src.contains("light /= sumaPesos"),
                "sin renormalizar, saltarse el corner apaga la cara en vez de cambiarla por el aire");
    }

    /**
     * Los cuatro o ninguno: cada shader del terreno declara `Sampler5` (la grilla) y activa el
     * define ANTES del include. (x_x)
     */
    @Test
    void losCuatroShadersDelTerrenoActivanLaRegla() throws IOException {
        for (Path p : TERRENO) {
            String src = sinComentarios(p);
            int define = src.indexOf("#define ORG_SAMPLING_SALTA_SOLIDOS");
            int include = src.indexOf("#include \"organellium_field.glsl\"");
            assertTrue(define >= 0, p.getFileName() + ": no activa ORG_SAMPLING_SALTA_SOLIDOS");
            assertTrue(include >= 0, p.getFileName() + ": no incluye organellium_field.glsl");
            assertTrue(define < include,
                    p.getFileName() + ": el define tiene que ir ANTES del include (o la regla no existe)");
            assertTrue(src.contains("Sampler5"),
                    p.getFileName() + ": sin la grilla (Sampler5) el predicado lee basura");
        }
    }
}
