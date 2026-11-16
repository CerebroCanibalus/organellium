// [DELTA] (2026-11-16) - Module: neoforge
//
// EL GATE DE LA HUELLA DE LA LEY (la cache del near tier).
//
// POR QUE EXISTE: el cache de la iluminacion se sirve SIN HORNEAR cuando el hash de contenido coincide
// (el mundo no cambio). Eso es correcto solo si la LEY que produjo el valor tampoco cambio: el hash de
// contenido protege del mundo, NO de nuestra aritmetica. Esa regla ya se incumplio dos veces y la
// segunda costo luz que no se actualizaba.
//
// La huella automatica (`huellaLey`) hashea el TEXTO de los kernels del horneado, asi que tocar la ley
// invalida los ficheros sin que nadie tenga que acordarse. Pero si un kernel se MUEVE de sitio, la
// huella se degrada en silencio a un hash de la RUTA: seguiria siendo estable (nadie notaria nada) y
// dejaria de proteger. Este test lo caza.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class OrganelliumFieldCacheTest {

    /**
     * TODOS los kernels de la ley se LEEN de verdad (no basta con que existan las rutas).
     *
     * <p>`kernelsLeidos()` cuenta los recursos que se pudieron abrir: si alguien mueve o renombra un
     * `.csh`/`.glsl` de la ley, baja y este test falla. (o_-)</p>
     */
    @Test
    void laHuellaCubreDeVerdadLosKernelsDelHorneado() {
        String[] rutas = OrganelliumFieldCache.rutasLey();
        assertTrue(rutas.length >= 4, "la ley son varios kernels (horneado, blur, rebote, atlas)");
        assertEquals(rutas.length, OrganelliumFieldCache.kernelsLeidos(),
                "alguna ruta de la ley no se pudo leer: la huella degradaria a un hash de la RUTA y "
                        + "dejaria de invalidar el cache (revisa la lista LEY)");
    }

    /**
     * La huella es ESTABLE dentro de una sesion y no es el valor de los ficheros viejos.
     *
     * <p>El int reservado de las cabeceras anteriores a la version 6 era 0; una huella 0 haria que esos
     * ficheros se colaran. (o_-)</p>
     */
    @Test
    void laHuellaEsEstableYNoEsElCeroDeLasCabecerasViejas() {
        int a = OrganelliumFieldCache.huellaLey();
        int b = OrganelliumFieldCache.huellaLey();
        assertEquals(a, b, "la huella tiene que ser la misma en toda la sesion (se cachea)");
        assertNotEquals(0, a, "0 es el valor reservado de las cabeceras viejas");
    }
}
