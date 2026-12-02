// [DELTA] LUMINA PERF (2026-12-01) - Module: neoforge
//
// LA PUERTA DE LA IMAGEN NULA: un pase no puede enlazar una imagen que no existe.
//
// POR QUE EXISTE. MEDIDO el 01-12 por la noche, y lo provoque yo: para ahorrar los ~2 ms del rebote
// cuando la cola del far tier esta apagada, puse `if (FAR_APORTA) updateBounce(cb);`. Las dos imagenes
// del rebote solo se creaban DENTRO de ese pase, asi que con la cola apagada -el default que eligio el
// General- `bounceImage()` devolvia null, el splat la enlazaba igual (`binding 6`) y el resultado no
// fue "no se ve el rebote":
//
//   NullPointerException: ... VulkanImage.getImageView() because the return value of
//       OrganelliumFarField.bounceImage() is null        (OrganelliumField.splat:6009)
//   Unreported exception thrown! Failed to submit draw command buffer: VK_ERROR_DEVICE_LOST
//   (la sesion se cortaba a los 6 s, con un frame de 869 ms)
//
// O sea: el brazo "con el campo encendido" llevaba TODA la fase muriendo a los 6-9 s, y el brazo
// apagado aguantaba 39. Yo lo estaba leyendo como "no llega al regimen".
//
// Es exactamente la landmine 264 (un interruptor que apaga lo que otra pieza ENLAZA) y tambien la 224
// (una lista de recursos que no cuadra deja el pase muerto). Las dos se ven en el log como un error
// repetido, no como un crash inmediato, asi que un gate de texto barato es la forma de que no vuelva.
//
// ASCII puro. (x_x)

package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class PaseSinImagenTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path FAR = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumFarField.java");

    private static String leer(Path p) throws Exception {
        return Files.readString(p).replace("\r\n", "\n");
    }

    /** El trozo de fuente entre dos anclas, SIN comentarios (landmine 240). (o_-) */
    private static String entre(String src, String desde, String hasta) {
        int a = src.indexOf(desde);
        int b = src.indexOf(hasta, a + desde.length());
        assertTrue(a >= 0 && b > a, "no se encontro el bloque `" + desde + "`");
        return src.substring(a, b).replaceAll("(?m)//.*$", "");
    }

    /**
     * **1) EL SPLAT NO ENLAZA UNA IMAGEN QUE PUEDE SER NULA.** La comprobacion tiene que estar ANTES
     * del `bindResources` y tiene que mirar las DOS imagenes del far tier, que son las que se crean
     * dentro de un pase que se puede apagar.
     */
    @Test
    void elSplatNoEnlazaUnaImagenNula() throws Exception {
        String src = leer(CAMPO);
        String splat = entre(src, "private static void splat(VkCommandBuffer cb, int sourceCount)",
                "splatPipeline.bindResources(");
        assertTrue(splat.contains("OrganelliumFarField.gatherImage() == null"),
                "la guarda tiene que mirar `gatherImage()`: es una de las dos que bindea el splat");
        assertTrue(splat.contains("OrganelliumFarField.bounceImage() == null"),
                "y `bounceImage()`, que es la que me reventaba: sin la cola encendida no la crea nadie "
                        + "salvo `prepararImagenes`");
        assertTrue(splat.contains("splatsSinImagen++;"),
                "y el corte tiene que CONTARSE: un pase que se salta sin contador es un pase que "
                        + "miente (landmine 222)");
    }

    /**
     * **2) LA PREPARACION VA FUERA DEL INTERRUPTOR.** `prepararImagenes()` crea las imagenes y no
     * depende de que el pase corra. Si se mete DENTRO del `if` del peso, volvemos al crash.
     */
    @Test
    void laPreparacionNoEstaDentroDelInterruptor() throws Exception {
        String src = leer(CAMPO);
        int iPrep = src.indexOf("OrganelliumFarField.prepararImagenes();");
        int iUpdate = src.indexOf("OrganelliumFarField.updateBounce(cb);");
        assertTrue(iPrep > 0, "el tick tiene que llamar a `prepararImagenes()`");
        assertTrue(iUpdate > 0, "el pase del rebote se sigue llamando desde el tick");
        assertTrue(iPrep < iUpdate,
                "la preparacion va ANTES de `updateBounce`: dentro del mismo condicional, con la "
                        + "cola apagada las imagenes no existen y el splat enlaza null");
        assertFalse(src.substring(iPrep, iUpdate).contains("}"),
                "no puede haber un cierre de bloque entre la preparacion y el pase: eso significaria "
                        + "que la preparacion vive dentro de un condicional");
    }

    /**
     * **3) LA PREPARACION CREA LAS DOS.** Un `prepararImagenes` que solo cree el gather deja el rebote
     * en null y el crash vuelve por la otra puerta.
     */
    @Test
    void laPreparacionCreaLasDosImagenes() throws Exception {
        String src = leer(FAR);
        String prep = entre(src, "public static boolean prepararImagenes()", "private static boolean ensureImages()");
        assertTrue(prep.contains("ensureImages()"), "tiene que crear el atlas del gather");
        assertTrue(prep.contains("ensureBounceImages()"), "y las dos del rebote");
    }
}
