// [DELTA] LUMINA PERF (2026-12-02) LA PUERTA DE LA MASCARA FUERA DEL PUSH CONSTANT.
//
// POR QUE EXISTE (el fallo latente que habia en el codigo, medido en el fuente): la mascara de tiles
// sucios viajaba en los push constants del splat (1.032 B) y del blur (1.008 B). El minimo que la API
// obliga a soportar son 128 B, y el codigo NO comprobaba el limite en ningun sitio: en una tarjeta que
// no acepte el rango, el pipeline NO SE CREA y el campo se queda muerto sin un solo error en el log.
// Peor: el blur declaraba `mask[32]` (128 B) mientras Java empujaba 250 uints, o sea leia fuera de su
// array declarado (el indice llega a 249). Aqui no revienta; en otro driver no esta medido.
//
// Y es el PRERREQUISITO de la caja configurable: la mascara crece con la caja (24^3 => 1.728 B,
// 32^3 => 4.096 B) y el push no crece. Con el buffer, el tamano lo deriva Java de SLOTS.
//
// Sin GPU en el flujo de verificacion, la puerta es TEXTUAL y de CONSTANTES: struct del push <= 128 B,
// la mascara en un `readonly buffer` y Java sin MASK_INTS en los dos tamanos del push.
//
// ASCII puro. (^_^)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

class MascaraEnBufferTest {

    private static final Path SPLAT = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh");
    private static final Path BLUR = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_blur/field_blur.csh");
    private static final Path JAVA = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");

    /** 128 B: lo que la API obliga a soportar. Por encima, el pipeline puede no crearse. */
    private static final int PUSH_MINIMO = 128;

    /**
     * **LOS DOS PUSH CABEN EN EL MINIMO QUE LA API GARANTIZA.**
     *
     * <p>No es un gate de estilo: un `VkPushConstantRange.size` por encima del limite del device es un
     * error de creacion del layout, y como el codigo no mira el resultado con detalle, lo que se ve en
     * juego es "la luz no existe". El numero sale del FUENTE, asi que una mascara que vuelva al struct
     * rompe esta puerta antes de compilar la GPU. (x_x)</p>
     */
    @Test
    void losDosPushCabenEnElMinimoGarantizado() throws Exception {
        for (Path f : List.of(SPLAT, BLUR)) {
            int uints = uintsDelPush(leer(f));
            System.out.printf(Locale.ROOT, "[mascara] %s: el push son %d uints (%d B)%n",
                    f.getFileName(), uints, uints * Integer.BYTES);
            assertTrue(uints * Integer.BYTES <= PUSH_MINIMO,
                    f.getFileName() + ": el push son " + (uints * Integer.BYTES) + " B y el minimo"
                            + " garantizado por la API son " + PUSH_MINIMO + " B. Un array de datos"
                            + " (la mascara) va en un SSBO, no aqui");
        }
    }

    /**
     * **LA MASCARA ES UN BUFFER DE TAMANO RUNTIME, NO UN ARRAY DEL PUSH.**
     *
     * <p>`uint sucios[];` (sin numero) es lo que permite que la caja crezca: el tamano lo pone Java
     * desde `SLOTS` al crear el `StorageBuffer`. Un array con numero aqui seria otra constante que se
     * queda atras cuando cambie la caja. (o_-)</p>
     */
    @Test
    void laMascaraViveEnUnBufferDeTamanoRuntime() throws Exception {
        for (Path f : List.of(SPLAT, BLUR)) {
            String src = leer(f);
            String push = bloqueDelPush(src);
            for (String linea : push.split("\n")) {
                String l = sinComentario(linea).trim();
                if (l.isEmpty() || l.startsWith("layout")) {
                    continue;
                }
                assertFalse(l.contains("["),
                        f.getFileName() + ": hay un array DENTRO del push constant. La mascara va en el"
                                + " buffer; si es otro dato, mira el limite de 128 B. Linea: " + l);
            }
            assertTrue(src.contains("readonly buffer SuciosMask"),
                    f.getFileName() + ": tiene que declarar el buffer de la mascara (`SuciosMask`)");
            assertTrue(src.contains("uint sucios[];"),
                    f.getFileName() + ": el array del buffer tiene que ser de tamano RUNTIME"
                            + " (`uint sucios[];`), no un numero");
            // Y las lecturas van al buffer, no al push.
            assertFalse(src.contains("pc.mask["),
                    f.getFileName() + ": queda una lectura de la mascara en el push (`pc.mask[`):"
                            + " tiene que leer `sucios[`");
        }
        // Los dos consumidores, con SU binding (el splat ya tenia 0..9 ocupados).
        assertTrue(leer(SPLAT).contains("binding = 10"), "el splat lee la mascara en el binding 10");
        assertTrue(leer(BLUR).contains("binding = 2"), "el blur lee la mascara en el binding 2");
    }

    /**
     * **JAVA NO VUELVE A METER LA MASCARA EN EL TAMANO DEL PUSH.**
     *
     * <p>El tamano del push y el struct del shader tienen que decir lo mismo. Si `MASK_INTS` reaparece
     * en `BLUR_PUSH_SIZE` o `SPLAT_PUSH_SIZE`, Java empuja 1.000 B mas de las que el shader declara y
     * el pipeline vuelve a chocar con el limite (o lee corrido, sin error). (???)</p>
     */
    @Test
    void javaNoMeteLaMascaraEnLosTamanosDelPush() throws Exception {
        String java = leer(JAVA);
        String blur = linea(java, "BLUR_PUSH_SIZE =");
        String splat = linea(java, "SPLAT_PUSH_SIZE =");
        assertFalse(blur.contains("MASK_INTS"), "BLUR_PUSH_SIZE vuelve a llevar la mascara: " + blur);
        assertFalse(splat.contains("MASK_INTS"), "SPLAT_PUSH_SIZE vuelve a llevar la mascara: " + splat);
        assertTrue(blur.contains("2 * Integer.BYTES"), "el push del blur son los dos parametros: " + blur);
        assertTrue(splat.contains("8 * Integer.BYTES"), "el push del splat son los ocho parametros: " + splat);
    }

    /**
     * **EL BUFFER SE CREA, SE SUBE Y SE BINDEA EN LOS DOS CONSUMIDORES.**
     *
     * <p>Una mascara declarada y no bindeada es "Expected N resources, got N-1" en el primer frame (la
     * luz muere con un stack en el log) o, si el pipeline se crea igual, basura. Las tres piezas van
     * juntas: el buffer, la subida con su barrera y los bindings. (o_O)</p>
     */
    @Test
    void elBufferSeSubeYSeBindeaEnLosDosConsumidores() throws Exception {
        String java = leer(JAVA);
        assertTrue(java.contains("private static StorageBuffer dirtyMaskBuffer;"),
                "falta el buffer de la mascara de tiles sucios");
        assertTrue(java.contains("private static void subirMascaraSucia(VkCommandBuffer cb)"),
                "falta la subida de la mascara al buffer");
        int bindeos = apariciones(java, "dirtyMaskBuffer.getId()");
        assertTrue(bindeos >= 3, "el buffer tiene que bindearse en el splat (binding 10) y en las DOS"
                + " pasadas del blur (binding 2): lo veo " + bindeos + " veces");
        assertTrue(java.contains("subirMascaraSucia(cb)"), "nadie sube la mascara al buffer");
        // Y guardado: si el buffer no existe, el blur no se lanza (antes eso era un NPE en cada frame).
        assertTrue(java.contains("|| blurPipeline == null || dirtyMaskBuffer == null"),
                "el blur tiene que salir si el buffer no existe: sin la guarda es un NPE por frame");
    }

    // ---------------------------------------------------------------- utilidades

    /** Lee un fuente tolerando bytes sueltos (los shaders llevan comentarios en latin-1). */
    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1).replace("\r", "");
    }

    /** El trozo entre `uniform XPush {` y `} pc;` del shader. */
    private static String bloqueDelPush(String src) {
        int ini = src.indexOf("uniform SplatPush {");
        String nombre = "} pc;";
        if (ini < 0) {
            ini = src.indexOf("uniform BlurPush {");
        }
        assertTrue(ini > 0, "no encuentro el struct del push constant");
        int fin = src.indexOf(nombre, ini);
        assertTrue(fin > ini, "no encuentro el cierre del struct del push constant");
        return src.substring(ini, fin);
    }

    /** Los uints que ocupa el push (los arrays multiplican; el comentario de cada linea no cuenta). */
    private static int uintsDelPush(String src) {
        int uints = 0;
        for (String linea : bloqueDelPush(src).split("\n")) {
            String l = sinComentario(linea).trim();
            if (l.isEmpty() || l.startsWith("layout")) {
                continue;
            }
            int corchete = l.indexOf('[');
            if (corchete > 0) {
                int cierra = l.indexOf(']', corchete);
                String dentro = l.substring(corchete + 1, cierra).trim();
                uints += dentro.isEmpty() ? 1 : Integer.parseInt(dentro);
            } else if (l.endsWith(";")
                    && (l.startsWith("uint ") || l.startsWith("int ") || l.startsWith("float "))) {
                uints++;
            }
        }
        return uints;
    }

    /**
     * La linea SIN su comentario. Sin esto, un `// [DELTA] ...` cuenta como un corchete de un array
     * (el gate se ponia rojo por el TEXTO, no por el contrato: landmine 239).
     */
    private static String sinComentario(String linea) {
        int c = linea.indexOf("//");
        return c >= 0 ? linea.substring(0, c) : linea;
    }

    /** La linea del fuente Java que declara un campo (la primera). */
    private static String linea(String java, String clave) {
        for (String l : java.split("\n")) {
            if (l.contains(clave)) {
                return l.trim();
            }
        }
        throw new AssertionError("no encuentro la declaracion: " + clave);
    }

    private static int apariciones(String src, String clave) {
        int n = 0;
        int i = src.indexOf(clave);
        while (i >= 0) {
            n++;
            i = src.indexOf(clave, i + clave.length());
        }
        return n;
    }
}
