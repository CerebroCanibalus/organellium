// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DE LA MEMORIA: QUE LO APAGADO NO SE PAGUE.
//
// El punto 4 de `docs/plans/lumina-rendimiento-2.md` es "que corra en PCs mucho peores". La primera
// vez que se publico el inventario (`[memoria]`) salio el atlas de sombra pidiendo 2.025 MB para un
// pase apagado (cerrado en `AtlasDeSombraTest`). Estas son las DOS piezas que quedaban de la misma
// forma:
//
//   1. LA IMAGEN DE LA GI. Con `organellium.lumina.bounce=false` (el default) nadie la escribe ni la
//      lee, y costaba 125 MB de tarjeta. Ahora es de 1x1, y si el jugador enciende la GI en caliente
//      se crea al tamano del atlas ANTES de que el kernel escriba (si no, todos los `imageStore`
//      caen fuera y se descartan en silencio).
//   2. EL ALBEDO DE HOST. Con la GI y el rebote apagados el productor escribe el NEUTRO en todas las
//      celdas: 125 MB de RAM guardaban una constante. Ahora se guarda 1 byte por muestra (el ALFA,
//      que es lo unico que usan el tinte y la marca de "subido") y el rgb se entrega como NEUTRO.
//
// LO QUE NO SE PUEDE VOLVER A ROMPER:
//   - con la GI apagada el shader NO LEE su imagen (1x1): fuera de los limites `imageLoad` devuelve un
//     valor INDEFINIDO por spec y entraria como luz inventada (`giOn` en el push del splat);
//   - la imagen de la GI nunca llega al bind en UNDEFINED;
//   - `muestra()` sigue devolviendo EXACTAMENTE lo que el productor escribiria.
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

class MemoriaDelCampoTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path ALBEDO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/SectionAlbedo.java");
    private static final Path SPLAT = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh");

    /**
     * **CON LA GI APAGADA LA IMAGEN ES DE 1x1, Y SE CREA DE VERDAD AL ENCENDERLA.**
     */
    @Test
    void laGiApagadaNoReservaElAtlas() throws Exception {
        String src = leer(CAMPO);
        assertTrue(src.contains("crearGiImage(GI_ENABLED ? ATLAS_W : 1"),
                "la imagen de la GI se tiene que dimensionar por si la GI esta encendida");
        String asegurar = entre(src, "private static boolean asegurarGiCompleta()", "/**");
        assertTrue(asegurar.contains("giImage.width == ATLAS_W"),
                "asegurarGiCompleta tiene que mirar el ancho: una imagen de 1x1 no sirve para escribir");
        assertTrue(asegurar.contains("crearGiImage(ATLAS_W, ATLAS_H_TOTAL)"),
                "y recrearla al tamano del atlas");
        // Y los tres sitios que la necesitan: encender en caliente, el kernel y el bind del splat.
        assertTrue(entre(src, "public static void setBounce(boolean on)", "BOUNCE_FINE_ENABLED = on;")
                        .contains("asegurarGiCompleta()"),
                "setBounce(true) tiene que crear la imagen ANTES de que el kernel escriba");
        assertTrue(entre(src, "private static void gi(VkCommandBuffer cb)", "try (MemoryStack")
                        .contains("asegurarGiCompleta()"),
                "el pase de la GI tiene que asegurarla (defensa en profundidad)");
        assertTrue(src.contains("giLayoutListo"),
                "la imagen tiene que llegar al bind en GENERAL al menos una vez (nunca en UNDEFINED)");
    }

    /**
     * **CON LA GI APAGADA EL SPLAT NO LEE SU IMAGEN.** Fuera de los limites, `imageLoad` devuelve un
     * valor indefinido por spec: con una imagen de 1x1 eso seria luz inventada en toda la caja.
     */
    @Test
    void elSplatNoLeeLaGiApagada() throws Exception {
        String glsl = leer(SPLAT);
        assertTrue(glsl.contains("uint giOn;"), "falta el flag en el push del splat");
        assertTrue(glsl.contains("(pc.giOn != 0u) ? vec3(imageLoad(giField, texel).rgb)"),
                "la lectura de la GI tiene que estar gateada por `giOn`");

        String src = leer(CAMPO);
        assertTrue(src.contains("SPLAT_PUSH.putInt(GI_ENABLED ? 1 : 0)"),
                "Java tiene que mandar el flag (si no, el shader lee siempre)");
        assertTrue(src.contains("SPLAT_PUSH_SIZE = 9 * Integer.BYTES"),
                "el push del splat paso a 9 uints: con 8, `giOn` leeria 4 bytes corridos");
    }

    /**
     * **EL ALBEDO DE HOST GUARDA 1 BYTE POR MUESTRA SIN COLOR, Y ENTREGA LO MISMO QUE ANTES.**
     *
     * <p>Es el contrato que hace segura la optimizacion: con la GI y el rebote apagados el productor
     * escribe el NEUTRO en todas las celdas, asi que reconstruirlo desde el alfa no inventa nada.</p>
     */
    @Test
    void elAlbedoDeHostGuardaUnByteSinColor() throws Exception {
        String src = leer(ALBEDO);
        assertTrue(src.contains("private static final boolean CON_COLOR ="),
                "el modo del albedo tiene que salir de si se usa el color");
        assertTrue(src.contains("SECTIONS * SAMPLES * (CON_COLOR ? Integer.BYTES : 1)"),
                "BYTES tiene que publicar el tamano REAL (el `[memoria]` del log lo usa)");
        assertTrue(src.contains("public static final int NEUTRO = 0x7F7F7F;"),
                "el neutro tiene que ser el MISMO literal que escribe `SectionEmitters` sin color");

        // El tamano real, medido sobre las constantes vivas.
        long esperado = (long) SectionAlbedo.SECTIONS * SectionAlbedo.SAMPLES
                * (SectionAlbedo.conColor() ? Integer.BYTES : 1);
        assertEquals(esperado, SectionAlbedo.BYTES,
                "BYTES y lo que se aloca tienen que decir lo mismo");

        // Y el dato: en el modo barato, el color que sale es el NEUTRO y la marca es la del tinte.
        int slot = 3;
        int s = 17;
        int indice = net.minecraft.world.item.DyeColor.RED.ordinal();
        SectionAlbedo.pon(slot, s, 0x123456, indice);
        int v = SectionAlbedo.muestra(slot, s);
        assertEquals(SectionAlbedo.ALFA_TINTE_BASE + indice, (v >>> 24) & 0xFF,
                "el alfa lleva el indice del tinte");
        assertEquals(SectionAlbedo.conColor() ? 0x123456 : SectionAlbedo.NEUTRO, v & 0xFFFFFF,
                "sin color el rgb es el neutro (lo que el productor escribe con el color apagado)");
        // [DELTA] MEMORIA (2026-12-10): la MARCA que sube la imagen R8 va en el byte BAJO.
        assertEquals(SectionAlbedo.ALFA_TINTE_BASE + indice, SectionAlbedo.muestraMarca(slot, s),
                "la marca del staging R8 es el alfa, en el byte bajo");
        SectionAlbedo.limpiar(slot);
        assertEquals(0, (SectionAlbedo.muestra(slot, 0) >>> 24) & 0xFF,
                "limpiar deja el alfa a 0: la marca de 'sin subir'");

        // Y el paso a color: existe y siembra desde el ALFA (la imagen de la GPU no cambia).
        String activar = entre(src, "public static synchronized void activarColor()", "/**");
        assertTrue(activar.contains("DATA = nuevo;") && activar.contains("ALFA = null;"),
                "activarColor tiene que quedarse con el array de color y soltar el de 1 byte");
        assertTrue(activar.contains("NEUTRO | ((ALFA[i] & 0xFF) << 24)"),
                "y sembrarlo con el MISMO valor que el modo barato ya entrega");
    }

    /**
     * **SIN COLOR EL ATLAS DEL ALBEDO ES R8 (31 MB, NO 125), Y EN CALIENTE SE CRECE A RGBA8
     * SEMBRANDO ANTES DE SUBIR.**
     *
     * <p>Tres cosas que se rompen en silencio: un formato sin tamano en el builder (imagen invalida),
     * una RGBA8 vacia que deja al tinte sin marca hasta re-barrer miles de secciones, y una subida
     * que corre ANTES de la siembra y la pisa. Las tres se atan aqui. (x_x)</p>
     */
    @Test
    void elAlbedoDeGpuEsR8SinColor() throws Exception {
        String src = leer(CAMPO);
        // [DELTA] MEMORIA (2026-12-10): la MARCA es R8 (31 MB, no 125) y el COLOR es OTRA imagen que
        // solo se llena cuando la GI/rebote esta encendido.
        String albedo = entre(src, "albedoImage = VulkanImage.builder(ATLAS_W, ATLAS_H_TOTAL)",
                ".createVulkanImage();");
        assertTrue(albedo.contains("VK_FORMAT_R8_UINT"), "la marca del albedo es R8");
        assertFalse(albedo.contains("VK_FORMAT_R8G8B8A8_UINT"), "no puede volver a ser RGBA8");
        assertTrue(src.contains("crearAlbedoColorImage((GI_ENABLED || BOUNCE_FINE_ENABLED) ? ATLAS_W : 1"),
                "el COLOR es otra imagen, a demanda (1x1 si la GI/rebote esta apagado)");
        String asegurar = entre(src, "private static void asegurarAlbedoColorCompleta()", "\n    }");
        assertTrue(asegurar.contains("crearAlbedoColorImage(ATLAS_W, ATLAS_H_TOTAL)"),
                "en caliente se crea el color al tamano del atlas");
        assertTrue(asegurar.contains("expandirAlbedoPendiente = true"),
                "la imagen nueva se siembra desde la R8 antes de que la subida la lea");
        String subida = entre(src, "private static void uploadAlbedo(VkCommandBuffer cb)", "long t0Albedo");
        assertTrue(subida.contains("expandPipeline.dispatch(") && subida.contains("return;"),
                "la siembra corre en la subida y ese frame no sube nada");
        // El formato R8 tiene que tener TAMANO en el builder o la imagen sale de 0 bytes.
        String img = leer(Path.of("src/main/java/net/vulkanmod/vulkan/texture/VulkanImage.java"));
        assertTrue(img.contains("case VK_FORMAT_R8_UINT -> 1;"),
                "formatSize tiene que conocer R8_UINT (default -> 0 = imagen invalida)");
    }

    private static String entre(String src, String desde, String hasta) {
        int a = src.indexOf(desde);
        assertTrue(a >= 0, "no encuentro `" + desde + "`");
        int b = src.indexOf(hasta, a + desde.length());
        return b < 0 ? src.substring(a) : src.substring(a, b);
    }

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }
}
