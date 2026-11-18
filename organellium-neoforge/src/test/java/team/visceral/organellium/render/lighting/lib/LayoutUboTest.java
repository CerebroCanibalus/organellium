// [DELTA] LUMINA 2.0 (2026-11-18) - puerta del LAYOUT UBO.
//
// Corre el parser contra el shader DE VERDAD y compara con los offsets que el propio fichero documenta
// (`terrain.fsh` dice: `u_OrgField` 368, `u_OrgPom` 384, `FogShadowMVP0` 400, `FogCameraPos` 148 floats,
// `FogShadowSplits` 160 floats...). Si el parser y el comentario coinciden, el parser es correcto y queda
// como red de seguridad: cualquier miembro nuevo mueve el total y este test lo dice.
//
// El caso real que hay que vigilar: `u_OrgFieldSec` se anadio AL FINAL (2026-11-14) despues de
// `FogShadowSplits` (que acaba en 652) => el bloque mide 672 y no 652. Si el espejo Java siguiera en 652,
// el ultimo vec4 se escribe FUERA del buffer: no da error de compilacion, da basura. (o_-)
package team.visceral.organellium.render.lighting.lib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class LayoutUboTest {

    private static final Path TERRAIN_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.fsh");

    private static LayoutUbo elBloqueDelTerreno() throws Exception {
        return LayoutUbo.desdeGlsl(Files.readString(TERRAIN_FSH));
    }

    /** Los offsets que el fichero documenta en sus comentarios, uno a uno. (o_-) */
    @Test
    void losOffsetsSonLosQueElShaderDocumenta() throws Exception {
        LayoutUbo ubo = elBloqueDelTerreno();
        System.out.print(ubo.informe());
        assertEquals("UBO", ubo.bloque(), "el bloque tiene que ser el UBO del terreno");
        assertEquals(368, ubo.offsetDe("u_OrgField"), "el comentario dice 368 y el espejo Java lo da por hecho");
        assertEquals(384, ubo.offsetDe("u_OrgPom"), "el comentario dice 384");
        assertEquals(388, ubo.offsetDe("u_OrgSunShadow"), "el comentario dice 97 floats = 388");
        assertEquals(400, ubo.offsetDe("FogShadowMVP0"), "los mat4 exigen 16 B: 400, no 392");
        assertEquals(592, ubo.offsetDe("FogCameraPos"), "148 floats");
        assertEquals(604, ubo.offsetDe("FogShadowIntensity"), "151 floats");
        assertEquals(608, ubo.offsetDe("FogShadowResolution"), "152 floats");
        assertEquals(624, ubo.offsetDe("FogShadowCameraPos"), "156 floats");
        assertEquals(640, ubo.offsetDe("FogShadowSplits"), "160 floats");
    }

    /**
     * EL TOTAL: `u_OrgFieldSec` es el ultimo y NO cabe en 652. Si esta prueba falla con 652, el bloque
     * perdio su ultimo miembro (y el Java que lo escribe esta corrompiendo 16 B). (o_-)
     */
    @Test
    void elBloqueTerminaEnElUltimoMiembroYNoAntes() throws Exception {
        LayoutUbo ubo = elBloqueDelTerreno();
        int campo = ubo.offsetDe("u_OrgFieldSec");
        assertTrue(campo > 0, "u_OrgFieldSec tiene que existir: es el origen de la caja en secciones");
        assertEquals(656, campo, "un vec4 despues de un vec3 en 640..652 se alinea a 656");
        assertEquals(672, ubo.bytes(), "el bloque mide 672 B, no los 652 del comentario viejo");
        assertTrue(ubo.bytes() % 16 == 0, "std140 redondea el total a 16");
    }

    /** Todo miembro cae en su alineacion y no se solapa con el anterior. (o_-) */
    @Test
    void ningunMiembroSeSolapa() throws Exception {
        LayoutUbo ubo = elBloqueDelTerreno();
        int finAnterior = 0;
        for (LayoutUbo.Campo c : ubo.campos()) {
            assertTrue(c.offset() >= finAnterior, "el miembro " + c.nombre() + " se solapa con el anterior");
            finAnterior = c.offset() + c.bytes();
        }
        assertTrue(ubo.campos().size() >= 20, "el UBO del terreno tiene mas de 20 miembros");
    }

    /** Un array de vec4 ocupa su stride de 16: 8 elementos = 128 B, no 8. (o_-) */
    @Test
    void losArraysUsanStrideDeDieciseis() throws Exception {
        LayoutUbo ubo = elBloqueDelTerreno();
        int a = ubo.offsetDe("u_DynLightArray");
        int b = ubo.offsetDe("u_DynLightParamsArray");
        assertTrue(a > 0 && b > 0, "los dos arrays de luces dinamicas tienen que existir");
        assertEquals(128, b - a, "8 vec4 ocupan 128 B");
    }

    /** Los tipos que no son std140 se rechazan en vez de inventar un offset. (o_-) */
    @Test
    void unTipoDesconocidoLanza() {
        String malo = "layout(binding = 0) uniform X {\n    vec4 ok;\n    sampler2D malo;\n};";
        boolean lanzo = false;
        try {
            LayoutUbo.desdeGlsl(malo);
        } catch (IllegalArgumentException e) {
            lanzo = true;
        }
        assertTrue(lanzo, "un sampler dentro de un UBO tiene que lanzar, no colocarse");
    }

    /** Un bloque pequeno conocido: el calculo base, a mano. (o_-) */
    @Test
    void unBloquePequenoDaLosOffsetsEsperados() {
        String src = "layout(binding = 2) uniform Y {\n"
                + "    float a;\n    vec3 b;\n    float c;\n    mat4 d;\n"
                + "    float e[4];\n};";
        LayoutUbo ubo = LayoutUbo.desdeGlsl(src);
        assertEquals(0, ubo.offsetDe("a"));
        assertEquals(16, ubo.offsetDe("b"), "un vec3 se alinea a 16");
        assertEquals(28, ubo.offsetDe("c"), "y el float que le sigue cabe en su cola (28..32)");
        assertEquals(32, ubo.offsetDe("d"), "un mat4 se alinea a 16");
        assertEquals(96, ubo.offsetDe("e"), "el array arranca despues del mat4");
        assertEquals(16 * 4, ubo.campos().get(4).bytes(), "float[4] en std140 ocupa 64 B, no 16");
    }
}
