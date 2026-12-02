// [DELTA] LUMINA PERF (2026-12-01) - Module: neoforge
//
// LA PUERTA DEL TRABAJO VACIO: un pase que no tiene nada que hacer no puede pagar el peaje igual.
//
// POR QUE EXISTE. Los cinco tramos de tarjeta partieron el frame del campo y dieron esto (mundo
// congelado, camara fija, `-Sec 40`):
//
//   horneado (subidas)  0,8-1,9 ms
//   fuentes             2,5-2,8 ms   <-- EL GRUESO
//   splat               0,01-0,11 ms
//   blur                0,25 ms
//   resto               0,00 ms
//
// Y dentro de `fuentes` habia dos piezas haciendo trabajo de tamaño fijo sin mirar si habia algo que
// hacer: la transicion del compuesto (131 MB) y el BORRADO del atlas de sombra de entidades (67
// millones de texeles con el cubo de 4). Las dos dejaron de correr vacias: `transiciones[evitadas]` y
// `sombrasVacias` lo cuentan.
//
// La parte delicada NO es el ahorro: es el LAYOUT. Estas dos imagenes se bindean como sampler, y el
// vendor NO conoce `VK_IMAGE_LAYOUT_GENERAL` (su switch no tiene ese caso) => una salida temprana que
// deje la imagen en GENERAL mata el cliente en el primer dibujo del terreno (medido el 2026-10-21).
// Por eso los dos gates comprueban, ademas del ahorro, que la salida es con el layout BUENO.
//
// ASCII puro. (x_x)

package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class PaseSinTrabajoTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");

    private static String leer(Path p) throws Exception {
        return Files.readString(p).replace("\r\n", "\n");
    }

    private static String entre(String src, String desde, String hasta) {
        int a = src.indexOf(desde);
        int b = src.indexOf(hasta, a + desde.length());
        assertTrue(a >= 0 && b > a, "no se encontro el bloque `" + desde + "`");
        return src.substring(a, b).replaceAll("(?m)//.*$", "");
    }

    /**
     * **1) LA SOMBRA DE ENTIDADES NO SE BORRA SI YA ESTA VACIA** — y si se sale, es con el atlas en
     * SHADER_READ_ONLY, nunca en GENERAL.
     */
    @Test
    void laSombraVaciaNoSeBorraYNoDejaGeneral() throws Exception {
        String src = leer(CAMPO);
        String sombra = entre(src, "private static void shadowEntities(VkCommandBuffer cb)",
                "private static void reducirPiramide(");
        assertTrue(sombra.contains("sombrasVacias++;"),
                "el ahorro tiene que CONTARSE: un pase que se salta sin contador es un pase que miente");
        int iSalida = sombra.indexOf("sombrasVacias++;");
        assertTrue(iSalida > 0, "tiene que existir la salida por 'no hay proyectores'");
        String antes = sombra.substring(0, iSalida);
        assertTrue(antes.contains("shadowAtlas.getCurrentLayout() == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL"),
                "la salida EXIGE que el atlas ya este en SHADER_READ_ONLY: salir con GENERAL mata el "
                        + "cliente en el primer dibujo del terreno (medido el 2026-10-21)");
        assertTrue(antes.contains("sombraProyectores == 0"),
                "y exige que el frame anterior tampoco tuviera proyectores: si no, quedaria la sombra "
                        + "del frame anterior pintada");
        assertTrue(antes.contains("movido"),
                "y que la caja no se haya movido: las celdas del atlas son de bloque, no de seccion");
    }

    /**
     * **2) EL COMPUESTO NO SE TRANSICIONA SI YA ESTA EN SOLO-LECTURA.** Una barrera de imagen entera
     * (131 MB) con el MISMO layout no cambia nada y no es gratis.
     */
    @Test
    void elCompuestoNoSeTransicionaSiYaEstaLegible() throws Exception {
        String src = leer(CAMPO);
        String pub = entre(src, "public static void publishToShaders(VkCommandBuffer cb)",
                "public static long transicionesEvitadas()");
        assertEqualsContiene(pub, "composite.getCurrentLayout() == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL",
                "la guarda tiene que comparar el layout ANTES de emitir la barrera");
        int iGuarda = pub.indexOf("composite.getCurrentLayout() == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL");
        int iBarrier = pub.indexOf("VulkanImage.transitionLayout");
        assertTrue(iGuarda > 0 && iBarrier > iGuarda,
                "la guarda va ANTES de `transitionLayout`, o no ahorra nada");
        assertTrue(pub.contains("transicionesEvitadas++;"),
                "y el ahorro se cuenta");
    }

    private static void assertEqualsContiene(String src, String aguja, String mensaje) {
        assertFalse(aguja.isEmpty(), "aguja vacia");
        assertTrue(src.contains(aguja), mensaje);
    }
}
