// [DELTA] VITRINA (2026-12-19) - LA PUERTA DEL CULLING DE BLOCK ENTITIES.
//
// QUE VIGILA: que la distancia se clampee a [16, 512], que el apoyo de distancia sea inclusivo
// (el borde exacto se dibuja, igual que antes con 9216.0 y `>`), que el default siga siendo 96
// y que el bucle del renderer use la perilla en vez del 96 cableado y el hook de NeoForge
// para la caja real. (o_-)
package team.visceral.organellium.render.be;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VitrinaTest {

    private static final Path WORLD_RENDERER = Path.of(
            "src/main/java/net/vulkanmod/render/chunk/WorldRenderer.java");

    @ParameterizedTest
    @CsvSource({
            "0, 96",
            "-5, 96",
            "1, 16",
            "15, 16",
            "16, 16",
            "96, 96",
            "512, 512",
            "513, 512",
            "99999, 512",
    })
    void laDistanciaSeClampeaYElCeroConservaElDefault(int pedido, int esperado) {
        assertEquals(esperado, Vitrina.clampDistancia(pedido));
        assertEquals(Vitrina.DISTANCIA_DEFECTO, Vitrina.clampDistancia(0), "0 = el default de antes");
        assertEquals(Vitrina.DISTANCIA_DEFECTO, Vitrina.clampDistancia(96));
    }

    /** El borde exacto se DIBUJA (el codigo viejo comparaba con `>`), y un pixel mas alla no. (o_-) */
    @Test
    void elBordeExactoDeLaDistanciaSeDibuja() {
        assertTrue(Vitrina.enDistancia(96.0, 0.0, 0.0, 96), "en el borde exacto SI");
        assertTrue(Vitrina.enDistancia(0.0, 96.0, 0.0, 96));
        assertTrue(Vitrina.enDistancia(0.0, 0.0, 96.0, 96));
        assertFalse(Vitrina.enDistancia(96.0001, 0.0, 0.0, 96));
        assertFalse(Vitrina.enDistancia(70.0, 70.0, 0.0, 96), "96^2 = 9216 < 9800");
        assertTrue(Vitrina.enDistancia(50.0, 50.0, 50.0, 96), "75^2 = 5625 <= 9216");
        // el cuadrado que usa el renderer es el mismo numero que la funcion pura
        assertEquals(96.0 * 96.0, Vitrina.distanciaCuadrada(), 1e-9);
    }

    /** El bucle del renderer usa Vitrina y la caja real (hook NeoForge); no queda el 9216 cableado. (o_-) */
    @Test
    void elRendererUsaLaVitrinaYNoElCuboFijo() throws Exception {
        String src = Files.readString(WORLD_RENDERER);
        assertTrue(src.contains("Vitrina.distanciaCuadrada()"), "falta la distancia de Vitrina");
        assertTrue(src.contains("getRenderBoundingBox(blockEntity)"), "falta la caja real del renderer");
        assertTrue(src.contains("frustum.isVisible("), "la caja tiene que pasar por el frustum");
        assertTrue(src.contains("shouldRenderOffScreen"), "los globales se saltan aqui (los dibuja vanilla)");
        assertFalse(src.contains("9216.0"), "el 96 cableado tiene que haber salido del bucle");
    }

    /** El cache de cofres cerrados esta cableado, con lista blanca ChestRenderer y kill-switch. (o_-) */
    @Test
    void elCacheDeCofresCerradosEstaCableadoYConKillSwitch() throws Exception {
        Path almacen = Path.of("src/main/java/team/visceral/organellium/render/be/VitrinaAlmacen.java");
        Path vitrina = Path.of("src/main/java/team/visceral/organellium/render/be/Vitrina.java");
        Path drawer = Path.of("src/main/java/net/vulkanmod/vulkan/Drawer.java");
        String a = Files.readString(almacen);
        String v = Files.readString(vitrina);
        String w = Files.readString(WORLD_RENDERER);
        String d = Files.readString(drawer);
        assertTrue(Vitrina.cacheActiva(), "el cache nace encendido");
        assertTrue(v.contains("organellium.render.be.cache"), "falta la clave del kill-switch");
        assertTrue(a.contains("renderer.getClass() == ChestRenderer.class"), "lista blanca: ChestRenderer exacto");
        assertTrue(a.contains("renderer.getClass() == BedRenderer.class"), "lista blanca: BedRenderer exacto");
        assertTrue(a.contains("getOpenNess(0.0f)") && a.contains("getOpenNess(1.0f)"),
                "un cofre abierto no se cachea");
        assertTrue(a.contains("BedBlockEntity"), "la cama entra en la firma por color y pareja");
        assertTrue(a.contains("LevelRenderer.getLightColor"), "la luz entra en la firma del cache");
        assertTrue(a.contains("new VertexBuffer(bytes, MemoryTypes.HOST_MEM)"),
                "la malla vive en un VertexBuffer persistente");
        assertTrue(a.contains("getViewDistance"), "respeta la distancia de vista del renderer");
        assertTrue(w.contains("VitrinaAlmacen.iniciarFrame")
                        && w.contains("VitrinaAlmacen.preparar")
                        && w.contains("VitrinaAlmacen.anotarVisible")
                        && w.contains("VitrinaAlmacen.dibujar"),
                "WorldRenderer tiene que usar el almacen");
        assertTrue(d.contains("public void drawCached(VertexBuffer vertexBuffer, int vertexCount)"),
                "Drawer tiene que exponer el dibujo del VertexBuffer persistente");
        // [DELTA] VITRINA LIT (2026-12-20): la malla vive en coordenadas de SECCION y la traslacion
        // va en ModelViewMat, pero el campo de LUMINA, la niebla y la luz dinamica se muestrean con
        // `Position` en el vertex shader => el origen de la seccion tiene que viajar en el UBO.
        assertTrue(a.contains("u_OrgEntityOffset"), "el offset de seccion tiene que ir al UBO del vertex");
        assertTrue(a.contains("ponerOffset(v.ox, v.oy, v.oz)"), "el dibujo del cache tiene que fijar el offset");
        assertTrue(a.indexOf("ponerOffset(") < a.indexOf("renderer.uploadAndBindUBOs(pipeline)"),
                "el offset se fija ANTES de subir el UBO");
        assertTrue(a.contains("limpiarOffset()"), "el offset se devuelve a 0 al terminar (camino vivo intacto)");
        String u = Files.readString(Path.of("src/main/java/net/vulkanmod/vulkan/shader/Uniforms.java"));
        assertTrue(u.contains("\"u_OrgEntityOffset\""), "falta el registro del uniform por nombre");
        String[] dirs = {"rendertype_entity_cutout", "rendertype_entity_cutout_no_cull",
                "rendertype_entity_cutout_no_cull_z_offset", "rendertype_entity_smooth_cutout",
                "rendertype_entity_solid", "rendertype_entity_translucent", "rendertype_entity_no_outline",
                "rendertype_entity_translucent_cull", "rendertype_armor_cutout_no_cull",
                "rendertype_entity_decal", "rendertype_item_entity_translucent_cull"};
        for (String dir : dirs) {
            String vsh = Files.readString(Path.of("src/main/resources/assets/vulkanmod/shaders/minecraft/core/"
                    + dir + "/" + dir + ".vsh"));
            assertTrue(vsh.contains("vec3 orgPos = Position + u_OrgEntityOffset.xyz;"),
                    dir + ": falta la posicion relativa a la camara");
            assertTrue(vsh.contains("gl_Position = MVP * vec4(Position, 1.0);"),
                    dir + ": la geometria sigue en Position (ModelViewMat traslada)");
            assertTrue(vsh.contains("fog_distance(orgPos, 0)"), dir + ": la niebla usa orgPos");
            assertTrue(vsh.contains("v_FragViewPos = orgPos;"), dir + ": la luz dinamica usa orgPos");
            assertTrue(vsh.contains("orgFieldMaskCerca(orgPos)") || vsh.contains("orgLuzEntidad(orgPos, UV2)"),
                    dir + ": el campo de LUMINA se muestrea en orgPos");
        }
    }
}
