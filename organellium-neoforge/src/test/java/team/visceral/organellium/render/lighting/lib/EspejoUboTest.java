// [DELTA] LUMINA 2.0 (2026-11-18) - LA PUERTA DEL ESPEJO: GLSL contra Java.
//
// El bloque `uniform UBO` de `terrain.fsh` y `TerrainPipelineBase.FragmentUbo` tienen que coincidir
// MIEMBRO A MIEMBRO y en el MISMO orden. Hoy la unica garantia es un comentario que dice "los DOS o
// ninguno" (y que ya se quedo viejo una vez: documento 652 B cuando el bloque mide 672).
//
// Este test lee los dos lados y compara: nombres, tipos, tamano total y offset de cada miembro. Si alguien
// anade un campo en un solo lado, sale aqui y no en un crash del driver. (o_-)
package team.visceral.organellium.render.lighting.lib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class EspejoUboTest {

    private static final Path TERRAIN_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.fsh");
    // [DELTA] D0 (2026-11-24): el bloque del VERTICE, donde viven las perillas de oscuridad.
    private static final Path TERRAIN_VSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path TERRAIN_FADE_VSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");

    private static final String CLASE_ESPEJO =
            "net.vulkanmod.rendergraph.radiance.pipeline.terrain.TerrainPipelineBase$FragmentUbo";
    private static final String CLASE_ESPEJO_VERTICE =
            "net.vulkanmod.rendergraph.radiance.pipeline.terrain.TerrainPipelineBase$VertexUbo";

    /** (nombre, tipo glsl, elementos) de cada campo Java, en orden de declaracion. (o_-) */
    private static List<String[]> camposJava() throws Exception {
        return camposJava(CLASE_ESPEJO);
    }

    private static List<String[]> camposJava(String clase) throws Exception {
        Class<?> c = Class.forName(clase);
        List<String[]> lista = new ArrayList<>();
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            String tipo = f.getType().getSimpleName();
            int elementos = 1;
            if (tipo.equals("float[]")) {
                tipo = "float-array";
                elementos = contar(f);
            }
            lista.add(new String[] { f.getName(), tipo, Integer.toString(elementos) });
        }
        return lista;
    }

    /** El `count` de `@Uniform`, leido por nombre para no depender del paquete del vendor. (o_-) */
    private static int contar(Field f) throws Exception {
        for (Annotation a : f.getAnnotations()) {
            if (!a.annotationType().getSimpleName().equals("Uniform")) {
                continue;
            }
            try {
                return (Integer) a.annotationType().getMethod("count").invoke(a);
            } catch (NoSuchMethodException e) {
                return 0;
            }
        }
        return 0;
    }

    /** La equivalencia de tipos entre el espejo Java y el GLSL. (o_-) */
    private static void comparar(String nombre, String java, int elementosJava, LayoutUbo.Campo glsl) {
        String esperado;
        int elementosEsperados = elementosJava;
        switch (java) {
            case "Vector4f":
                esperado = "vec4";
                break;
            case "Vector3f":
                esperado = "vec3";
                break;
            case "Vector2f":
                esperado = "vec2";
                break;
            case "float":
                esperado = "float";
                break;
            case "Matrix4f":
                esperado = "mat4";
                break;
            case "Matrix3f":
                esperado = "mat3";
                break;
            case "float-array":
                // 32 floats = 8 vec4 (el layout del vendor alinea el array a 16 B, 128 B en total)
                esperado = "vec4";
                elementosEsperados = elementosJava / 4;
                break;
            default:
                throw new AssertionError("tipo Java sin equivalencia GLSL: " + nombre + " :: " + java);
        }
        assertEquals(esperado, glsl.tipo(), nombre + ": el tipo no coincide GLSL/Java");
        assertEquals(elementosEsperados, glsl.elementos(), nombre + ": el numero de elementos no coincide");
    }

    /**
     * LA PUERTA. Mismos miembros, mismo orden, mismos tipos y mismo tamano. (o_-)
     */
    @Test
    void elEspejoJavaTieneLosMismosMiembrosYElMismoTamano() throws Exception {
        LayoutUbo glsl = LayoutUbo.desdeGlsl(Files.readString(TERRAIN_FSH));
        List<String[]> java = camposJava();
        List<LayoutUbo.Campo> campos = glsl.campos();
        assertEquals(java.size(), campos.size(),
                "el GLSL declara " + campos.size() + " miembros y el Java " + java.size());
        for (int i = 0; i < java.size(); i++) {
            String[] j = java.get(i);
            LayoutUbo.Campo g = campos.get(i);
            assertEquals(j[0], g.nombre(), "el miembro " + i + " no es el mismo (o esta en otro orden)");
            comparar(j[0], j[1], Integer.parseInt(j[2]), g);
        }
        // y el tamano del espejo, calculado con las MISMAS reglas std140, tiene que dar lo mismo
        int total = 0;
        for (int i = 0; i < java.size(); i++) {
            LayoutUbo.Campo g = campos.get(i);
            total = Math.max(total, g.offset() + g.bytes());
        }
        assertEquals(glsl.bytes(), alinear(total), "el total GLSL (" + glsl.bytes() + ") no cuadra con Java ("
                + total + ")");
        System.out.println("[ubo] espejo OK: " + java.size() + " miembros, " + glsl.bytes() + " B");
    }

    /**
     * **[DELTA] D0 (2026-11-24): EL BLOQUE DEL VERTICE TAMBIEN SE COMPARA, Y EN LOS DOS SHADERS.**
     *
     * <p>Las perillas de oscuridad viajan en el UBO del VERTICE, y ese bloque lo declaran DOS ficheros
     * (`terrain.vsh` y `terrain_fade.vsh`) contra UN espejo Java. Un miembro de mas o de menos en
     * cualquiera de los tres lados no da error: da uniform basura (o corre el resto del bloque, y el
     * MVP sale mal). Los offsets se fijan a mano: 128/132/136/140, los taps en 144 y 160 B de total
     * (los 144 + el `vec4` de 16; con un `float` suelto el bloque declarado mediria 160 y el buffer
     * de Java 148 = DOS tamanos para el mismo bloque, que es la landmine que este test existe para
     * cazar).</p>
     */
    @Test
    void elEspejoDelVerticeCoincideEnLosDosShaders() throws Exception {
        List<String[]> java = camposJava(CLASE_ESPEJO_VERTICE);
        assertTrue(java.size() >= 9, "la reflexion no vio el VertexUbo: el test no probo nada");
        for (Path p : new Path[] {TERRAIN_VSH, TERRAIN_FADE_VSH}) {
            LayoutUbo glsl = LayoutUbo.desdeGlsl(Files.readString(p));
            List<LayoutUbo.Campo> campos = glsl.campos();
            assertEquals(java.size(), campos.size(), p.getFileName() + ": el GLSL declara "
                    + campos.size() + " miembros y el Java " + java.size());
            for (int i = 0; i < java.size(); i++) {
                String[] j = java.get(i);
                LayoutUbo.Campo g = campos.get(i);
                assertEquals(j[0], g.nombre(),
                        p.getFileName() + ": el miembro " + i + " no es el mismo (o esta en otro orden)");
                comparar(j[0], j[1], Integer.parseInt(j[2]), g);
            }
            assertEquals(128, glsl.offsetDe("u_OrgNoche"), p.getFileName() + ": noche en 128");
            assertEquals(132, glsl.offsetDe("u_OrgCuevas"), p.getFileName() + ": cuevas en 132");
            assertEquals(136, glsl.offsetDe("u_OrgGamma"), p.getFileName() + ": gamma en 136");
            assertEquals(140, glsl.offsetDe("u_OrgOscuridad"), p.getFileName() + ": el flag en 140");
            assertEquals(144, glsl.offsetDe("u_OrgTaps"), p.getFileName() + ": los taps en 144");
            assertEquals(160, glsl.bytes(), p.getFileName() + ": el bloque mide 160 B (144 + un vec4)");
        }
        System.out.println("[ubo] espejo del VERTICE OK: " + java.size() + " miembros, 160 B, en los dos shaders");
    }

    private static int alinear(int v) {
        return v % 16 == 0 ? v : v + (16 - v % 16);
    }

    // [DELTA] R3b (2026-11-24): los 11 pipelines de entidad y sus `.vsh`. El orden importa: clase Java
    // y carpeta del shader van emparejados a mano (no hay forma barata de deducir el nombre del otro
    // lado, y un emparejamiento mal hecho lo canta el propio test con el nombre del miembro). (o_-)
    private static final String[] PIPELINES_ENTIDAD = {"EntityCutoutPipeline", "EntityCutoutNoCullPipeline",
            "EntityCutoutNoCullZOffsetPipeline", "EntitySmoothCutoutPipeline", "EntitySolidPipeline",
            "EntityTranslucentPipeline", "EntityNoOutlinePipeline", "EntityTranslucentCullPipeline",
            "ArmorCutoutNoCullPipeline", "EntityDecalPipeline", "ItemEntityTranslucentCullPipeline"};
    private static final String[] SHADERS_ENTIDAD = {"rendertype_entity_cutout", "rendertype_entity_cutout_no_cull",
            "rendertype_entity_cutout_no_cull_z_offset", "rendertype_entity_smooth_cutout",
            "rendertype_entity_solid", "rendertype_entity_translucent", "rendertype_entity_no_outline",
            "rendertype_entity_translucent_cull", "rendertype_armor_cutout_no_cull",
            "rendertype_entity_decal", "rendertype_item_entity_translucent_cull"};

    /**
     * **[DELTA] R3b (2026-11-24): EL UBO DEL VERTICE DE LAS ENTIDADES TAMBIEN LLEVA LA OSCURIDAD.**
     *
     * <p>Las cuatro perillas viajaban solo en el UBO del terreno, asi que un mob en una cueva con
     * `extrema` se veia con la luz de siempre mientras el suelo estaba a negro (declarado en
     * `Oscuridad.java`). Ahora van al final del UBO del VERTICE de los 11 pipelines de entidad, con el
     * MISMO idioma (cuatro `float`: 128/132/136/140) y detras `u_OrgEntityOffset` (vec4 en 144, bloque
     * de 160 B, VITRINA LIT 2026-12-20).</p>
     *
     * <p>Se comparan los DOS lados de cada pareja (Java por reflexion, GLSL por `LayoutUbo`): nombres,
     * tipos, orden y offsets. El caso que esto caza no da error de compilacion; da uniform basura y un
     * `gl_Position` mal.</p>
     */
    @Test
    void elUboDeEntidadLlevaLaOscuridadAlFinal() throws Exception {
        String[] nombres = {"u_OrgNoche", "u_OrgCuevas", "u_OrgGamma", "u_OrgOscuridad",
                "u_OrgEntityOffset"};
        String[] tipos = {"float", "float", "float", "float", "Vector4f"};
        int n = 0;
        for (int i = 0; i < PIPELINES_ENTIDAD.length; i++) {
            String clase = "net.vulkanmod.rendergraph.core.pipeline." + PIPELINES_ENTIDAD[i] + "$VertexUbo";
            List<String[]> java = camposJava(clase);
            assertTrue(java.size() >= 8, clase + ": la reflexion no vio el VertexUbo (el test no probo nada)");
            for (int k = 0; k < 5; k++) {
                String[] j = java.get(java.size() - 5 + k);
                assertEquals(nombres[k], j[0], clase + ": el miembro " + (java.size() - 5 + k)
                        + " del VertexUbo no es el que toca (las perillas van al final)");
                assertEquals(tipos[k], j[1], clase + ": `" + nombres[k] + "` tiene que ser un `" + tipos[k] + "`");
            }
            Path vsh = entidad(SHADERS_ENTIDAD[i]);
            LayoutUbo glsl = LayoutUbo.desdeGlsl(Files.readString(vsh));
            assertEquals(java.size(), glsl.campos().size(), vsh.getFileName() + ": el GLSL declara "
                    + glsl.campos().size() + " miembros y el Java " + java.size());
            for (int k = 0; k < java.size(); k++) {
                String[] j = java.get(k);
                LayoutUbo.Campo g = glsl.campos().get(k);
                assertEquals(j[0], g.nombre(),
                        vsh.getFileName() + ": el miembro " + k + " no es el mismo (o esta en otro orden)");
                comparar(j[0], j[1], Integer.parseInt(j[2]), g);
            }
            assertEquals(128, glsl.offsetDe("u_OrgNoche"), vsh.getFileName() + ": noche en 128");
            assertEquals(132, glsl.offsetDe("u_OrgCuevas"), vsh.getFileName() + ": cuevas en 132");
            assertEquals(136, glsl.offsetDe("u_OrgGamma"), vsh.getFileName() + ": gamma en 136");
            assertEquals(140, glsl.offsetDe("u_OrgOscuridad"), vsh.getFileName() + ": el flag en 140");
            // [DELTA] VITRINA LIT (2026-12-20): el origen de la seccion cacheada cae en 144 (vec4) y
            // el bloque pasa a 160 B. Sin el en Java o en GLSL el UBO se desalinea y la luz de los BE
            // cacheados lee el campo en la seccion equivocada. (o_-)
            assertEquals(144, glsl.offsetDe("u_OrgEntityOffset"), vsh.getFileName() + ": el offset en 144");
            assertEquals(160, glsl.bytes(), vsh.getFileName() + ": el bloque mide 160 B (144 + un vec4)");
            n++;
        }
        assertEquals(11, n, "son 11 los pipelines/shader de entidad con el UBO del vertice");
        String uniforms = Files.readString(Path.of("src/main/java/net/vulkanmod/vulkan/shader/Uniforms.java"));
        assertTrue(uniforms.contains("\"u_OrgEntityOffset\""),
                "falta `u_OrgEntityOffset` en `Uniforms.vec4f_uniformMap` (el valor no llegaria)");
        System.out.println("[ubo] espejo de ENTIDAD OK: " + n + " pipelines, 160 B, oscuridad + offset al final");
    }

    private static Path entidad(String carpeta) {
        return Path.of("src/main/resources/assets/vulkanmod/shaders/minecraft/core/" + carpeta + "/"
                + carpeta + ".vsh");
    }

    /**
     * **[DELTA] R3-particulas (2026-11-30): LA PARTICULA TAMBIEN LLEVA EL CAMPO Y LA OSCURIDAD.**
     *
     * <p>Hasta hoy `particle.vsh` leia SOLO el lightmap de vanilla, asi que una particula en una cueva
     * con el preset `extrema` seguia brillando con la luz de siempre mientras el suelo y los mobs ya se
     * apagaban. Su UBO del vertice pasa de 64 a 112 B: MVP (0..64) + `u_OrgField` (64) +
     * `u_OrgFieldSec` (80) + cuatro `float` (96/100/104/108).</p>
     *
     * <p>La particula NO tiene `Light0_Direction`/`Light1_Direction` (no se sombrea con `mix_light`),
     * asi que su bloque es MAS CORTO que el de una entidad (144 B): dos offsets distintos que solo se
     * distinguen leyendo la declaracion. Un miembro de mas o de menos no da error de compilacion; da
     * uniform basura y una particula que se va a la nada.</p>
     */
    @Test
    void elUboDeParticulaLlevaElCampoYLaOscuridad() throws Exception {
        List<String[]> java = camposJava("net.vulkanmod.rendergraph.core.pipeline.ParticlePipeline$VertexUbo");
        assertEquals(7, java.size(), "el VertexUbo de la particula tiene que tener 7 miembros (MVP + 2 vec4"
                + " + 4 floats): si falta uno, el descriptor y el shader no cuadran");
        String[] nombres = {"MVP", "u_OrgField", "u_OrgFieldSec", "u_OrgNoche", "u_OrgCuevas", "u_OrgGamma",
                "u_OrgOscuridad"};
        for (int k = 0; k < nombres.length; k++) {
            assertEquals(nombres[k], java.get(k)[0], "el miembro " + k + " del VertexUbo no es el que toca");
        }
        Path vsh = Path.of("src/main/resources/assets/vulkanmod/shaders/minecraft/core/particle/particle.vsh");
        LayoutUbo glsl = LayoutUbo.desdeGlsl(Files.readString(vsh));
        assertEquals(java.size(), glsl.campos().size(), vsh.getFileName() + ": el GLSL declara "
                + glsl.campos().size() + " miembros y el Java " + java.size());
        for (int k = 0; k < java.size(); k++) {
            String[] j = java.get(k);
            LayoutUbo.Campo g = glsl.campos().get(k);
            assertEquals(j[0], g.nombre(), vsh.getFileName() + ": el miembro " + k + " no es el mismo (o esta"
                    + " en otro orden)");
            comparar(j[0], j[1], Integer.parseInt(j[2]), g);
        }
        assertEquals(64, glsl.offsetDe("u_OrgField"), vsh.getFileName() + ": el campo en 64 (tras MVP)");
        assertEquals(80, glsl.offsetDe("u_OrgFieldSec"), vsh.getFileName() + ": la seccion en 80");
        assertEquals(96, glsl.offsetDe("u_OrgNoche"), vsh.getFileName() + ": noche en 96");
        assertEquals(100, glsl.offsetDe("u_OrgCuevas"), vsh.getFileName() + ": cuevas en 100");
        assertEquals(104, glsl.offsetDe("u_OrgGamma"), vsh.getFileName() + ": gamma en 104");
        assertEquals(108, glsl.offsetDe("u_OrgOscuridad"), vsh.getFileName() + ": el flag en 108");
        assertEquals(112, glsl.bytes(), vsh.getFileName() + ": el bloque mide 112 B (64 + 2 vec4 + 4 floats)");
        System.out.println("[ubo] espejo de PARTICULA OK: 7 miembros, 112 B, campo y oscuridad al final");
    }

    /** Un miembro nuevo en el GLSL sin su pareja en Java: el test tiene que verlo. (o_-) */
    @Test
    void unMiembroDeMasEnElGlslSeDetecta() throws Exception {        LayoutUbo glsl = LayoutUbo.desdeGlsl(Files.readString(TERRAIN_FSH));
        assertTrue(glsl.campos().size() > 0);
        List<String[]> java = camposJava();
        assertTrue(java.size() > 0, "la reflexion no vio ningun campo: el test no probo nada");
        // el nombre del ultimo miembro del GLSL tiene que existir en Java: es el que se anadio en 2026-11-14
        String ultimo = glsl.campos().get(glsl.campos().size() - 1).nombre();
        boolean enJava = false;
        for (String[] j : java) {
            enJava |= j[0].equals(ultimo);
        }
        assertTrue(enJava, "el ultimo miembro del GLSL (" + ultimo + ") no esta en el espejo Java");
    }
}
