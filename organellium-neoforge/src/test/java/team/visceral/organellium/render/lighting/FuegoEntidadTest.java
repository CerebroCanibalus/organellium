// [DELTA] LUMINA PERF (2026-12-21) - GATE DEL FULLBRIGHT DE ENTIDAD ARDIENDO.
//
// POR QUE EXISTE: en vanilla una entidad ardiendo tiene luz de BLOQUE 15 (`EntityRenderer
// .getBlockLightLevel` devuelve 15 si `isOnFire()`) y el sprite de fuego se dibuja con
// `setLight(240)` (bloque 15, cielo 0). Nuestro campo sustituia ese termino por el del campo
// (naranja y con difuso 0.55 en los lados) => el mob y su llama salian oscurecidos. El arreglo:
// `orgPlenaLuzEntidad` (en `organellium_field.glsl`) tambien considera fullbright el bloque 15, y
// los 11 shaders de entidad + la particula lo llaman. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FuegoEntidadTest {

    private static final Path BASE = Path.of("src/main/resources/assets/vulkanmod/shaders");

    private static String leer(Path p) throws Exception {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "rendertype_entity_cutout",
        "rendertype_entity_cutout_no_cull",
        "rendertype_entity_cutout_no_cull_z_offset",
        "rendertype_entity_smooth_cutout",
        "rendertype_entity_solid",
        "rendertype_entity_translucent",
        "rendertype_armor_cutout_no_cull",
        "rendertype_entity_decal",
        "rendertype_entity_no_outline",
        "rendertype_entity_translucent_cull",
        "rendertype_item_entity_translucent_cull",
        "particle"
    })
    void elFuegoYElMobArdiendoSonPlenaLuzDeBloque15(String carpeta) throws Exception {
        String shader = leer(BASE.resolve("minecraft/core/" + carpeta + "/" + carpeta + ".vsh"));
        String codigo = shader.replaceAll("(?m)//.*$", "");
        assertTrue(codigo.contains("orgPlenaLuzEntidad("),
                carpeta + ": tiene que usar la plena luz de entidad (bloque 15 = fullbright) (^o^)");
    }

    @Test
    void laReglaEsElBloqueQuinceDelLightmap() throws Exception {
        String campo = leer(BASE.resolve("include/organellium_field.glsl"));
        String codigo = campo.replaceAll("(?m)//.*$", "");
        int i = codigo.indexOf("bool orgPlenaLuzEntidad(");
        assertTrue(i > 0, "falta el ayudante orgPlenaLuzEntidad (o_-)");
        String cuerpo = codigo.substring(i, Math.min(codigo.length(), i + 260));
        assertTrue(cuerpo.contains("(lightUV.x >> 4) >= 15"),
                "el bloque 15 es `lightUV.x >> 4 == 15`; un umbral distinto deja sin fullbright a "
                        + "isOnFire() o lo da a niveles medios (o_-)");
    }
}
