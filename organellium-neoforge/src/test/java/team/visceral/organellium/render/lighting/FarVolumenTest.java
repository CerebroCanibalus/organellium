// [DELTA] R1 (2026-11-24): LA PUERTA DE LA LEY DE DISTANCIA DEL CAMPO LEJANO.
//
// QUE VIGILA: que el far tier (celdas de 8) y el horneado (muestras por bloque) midan la distancia con
// la MISMA ley, y que esa ley sea DE VOLUMEN A VOLUMEN y no de centro a punto.
//
// POR QUE EXISTE: los dos shaders se tocaron en dias distintos. El horneado paso a "distancia a la
// CAJA del emisor" el 23-11 (S5-P1: la lava es un VOLUMEN, vanilla da 15 a todo su interior y baja 1
// por bloque desde el BORDE), y el far tier se quedo con `center - ep`. Consecuencias medidas en
// juego: el pozo empezaba ya atenuado en la celda que toca al emisor, el cruce near/far hacia
// ESCALON (una capa mide por bloque y la otra por celda de 8) y el radio efectivo cambiaba +-4
// bloques segun donde cayera la celda, con lo que la cola dejaba de ser isotropa aunque la ley
// euclidea estuviera bien. Es la misma clase de bug que las landmines 175/200: la ley escrita dos
// veces y una de las dos en otras unidades. (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FarVolumenTest {

    /** El far tier (celdas de 8 bloques). */
    private static final String FAR = "/assets/vulkanmod/shaders/basic/field_far/field_far.csh";
    /** El horneado (referencia de la ley: por bloque). */
    private static final String BAKE = "/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh";

    /** @return el texto del recurso del classpath (lo mismo que empaqueta el jar). (o_-) */
    private static String leer(String ruta) {
        try (InputStream in = FarVolumenTest.class.getResourceAsStream(ruta)) {
            assertNotNull(in, "falta el recurso " + ruta);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new AssertionError("no pude leer " + ruta, e);
        }
    }

    /** El fuente sin comentarios (los comentarios citan el codigo viejo a proposito). (o_-) */
    private static String codigo(String ruta) {
        return leer(ruta).replaceAll("(?m)//.*$", "").replaceAll("\\s+", " ");
    }

    /**
     * LA FORMA. Los dos shaders tienen que medir con `max(max(boxMin - X, Y - boxMax), 0)`: la
     * distancia entre dos cajas. Si una de las dos copias vuelve a restar dos puntos, el campo
     * cambia de ley sin que nada avise.
     */
    @Test
    void lasDosCapasMidenDeCajaACaja() {
        String far = codigo(FAR);
        String bake = codigo(BAKE);
        for (String[] par : new String[][] {{"far", far}, {"bake", bake}}) {
            String nombre = par[0];
            String s = par[1];
            assertTrue(s.contains("max(max(boxMin -"),
                    nombre + ": falta la distancia de CAJA a CAJA (`max(max(boxMin - X, Y - boxMax), 0)`)");
            assertTrue(s.contains("ivec3(0))"),
                    nombre + ": falta el recorte a 0 (`ivec3(0)`) de la distancia a la caja");
        }
        // El far tier NO puede volver a medir del centro de la celda al punto del emisor.
        assertFalse(far.contains("center - ep"),
                FAR + ": el far tier volvio a `center - ep` (centro de la celda contra el punto del"
                        + " emisor): el pozo empieza atenuado y el cruce con el horneado hace escalon");
        // Y el horneado no puede haber perdido su rama de volumen.
        assertTrue(bake.contains("if (extendido)"),
                BAKE + ": el horneado perdio la rama de volumen (`if (extendido)`)");
    }

    /**
     * EL CONTRATO DEL AABB. El volumen del emisor viaja en los bits 16..27 de `u0` (6 bits min + 6 bits
     * max, coordenadas 0..3 dentro de la celda de 4). Si las dos copias descomprimen distinto, una
     * mide otra caja. ESPEJO: `SectionEmitters` (paquete del AABB) y `AABB_SHIFT = 16`.
     */
    @Test
    void lasDosCopiasDescomprimenElMismoAabb() {
        for (String ruta : new String[] {FAR, BAKE}) {
            String s = codigo(ruta);
            assertTrue(s.contains("(u0 >> 16u) & 0xFFFu"),
                    ruta + ": el AABB tiene que salir de los bits 16..27 de u0 (mascara 0xFFF)");
            assertTrue(s.contains("ep & ivec3(~3)"),
                    ruta + ": la base del AABB es la celda de 4 (`ep & ~3`)");
            assertTrue(s.contains("& 3u"),
                    ruta + ": cada eje del AABB sale de 2 bits (`& 3u`)");
            // El eje X no lleva desplazamiento (bits 0..1); Y y Z, y los tres del max, si.
            for (String bits : new String[] {"2u", "4u", "6u", "8u", "10u"}) {
                assertTrue(s.contains(">> " + bits),
                        ruta + ": falta el desplazamiento " + bits + " del AABB (6 bits por eje:"
                                + " min en 0/2/4 y max en 6/8/10)");
            }
        }
    }

    /**
     * EL PUNTO SIGUE SIENDO PUNTO. Un emisor puntual (una antorcha) no tiene volumen: su caja es su
     * posicion. Si alguien le aplica la caja de 4 de la celda, el pozo de la antorcha creceria.
     */
    @Test
    void elEmisorPuntualTieneCajaDeUnBloque() {
        String far = codigo(FAR);
        assertTrue(far.contains("ivec3 boxMin = ep;"),
                FAR + ": el emisor puntual tiene que empezar con `boxMin = ep` (caja de un bloque)");
        assertTrue(far.contains("ivec3 boxMax = ep;"),
                FAR + ": el emisor puntual tiene que empezar con `boxMax = ep` (caja de un bloque)");
    }
}
