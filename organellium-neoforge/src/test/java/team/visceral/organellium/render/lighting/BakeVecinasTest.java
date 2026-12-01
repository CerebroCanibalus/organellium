// [DELTA] S5-B1 (2026-11-23): LA PUERTA DEL PRE-PASE DE VECINAS. (⌒‿⌒)
//
// `field_bake.csh` ya no recorre las 27 secciones vecinas por CADA muestra: un pre-pase decide, por
// vecina, si ALGUN emisor suyo puede alcanzar el AABB de la seccion que se hornea. La optimizacion
// solo es licita si el criterio NO pierde ningun emisor, y eso es lo que se prueba aqui: la
// distancia MINIMA del emisor al AABB de la seccion es exactamente el minimo de sus distancias a
// los 4.096 bloques, asi que `dmin >= reach` implica que NINGUN bloque de la seccion lo alcanza.
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;

import org.junit.jupiter.api.Test;

class BakeVecinasTest {

    /** Distancia MINIMA de un punto (bloque) al AABB de una seccion, como la calcula el shader. */
    private static int dminAlAabb(int sx, int sy, int sz, int ex, int ey, int ez) {
        int minX = sx * 16;
        int minY = sy * 16;
        int minZ = sz * 16;
        int dx = Math.max(Math.max(minX - ex, ex - (minX + 15)), 0);
        int dy = Math.max(Math.max(minY - ey, ey - (minY + 15)), 0);
        int dz = Math.max(Math.max(minZ - ez, ez - (minZ + 15)), 0);
        return (int) Math.sqrt((double) (dx * dx + dy * dy + dz * dz));
    }

    /**
     * SI EL PRE-PASE DESCARTA UNA VECINA, NINGUN BLOQUE DE LA SECCION LA NECESITA.
     *
     * <p>Se recorre con fuerza bruta los 4.096 bloques de la seccion: el criterio del pre-pase es
     * `dmin < reach`, y el del bucle es `dist(bloque) < reach`. Si el primero dice que no, el
     * segundo no puede decir que si. (o_-)</p>
     */
    @Test
    void descartarUnaVecinaNoPierdeNingunEmisor() {
        Random rnd = new Random(20261123L);
        for (int caso = 0; caso < 400; caso++) {
            int sx = rnd.nextInt(41) - 20;
            int sy = rnd.nextInt(41) - 20;
            int sz = rnd.nextInt(41) - 20;
            // Un emisor en CUALQUIER bloque del mundo (dentro y fuera de la seccion).
            int ex = sx * 16 + rnd.nextInt(97) - 48;
            int ey = sy * 16 + rnd.nextInt(97) - 48;
            int ez = sz * 16 + rnd.nextInt(97) - 48;
            int reach = 4 + rnd.nextInt(12);          // 4..15, el rango real de un emisor

            int dmin = dminAlAabb(sx, sy, sz, ex, ey, ez);
            boolean prePaseDiceQueAlcanza = dmin < reach;

            // Fuerza bruta: ¿algun bloque de la seccion esta a < reach?
            boolean algunBloqueAlcanza = false;
            for (int ly = 0; ly < 16 && !algunBloqueAlcanza; ly++) {
                for (int lz = 0; lz < 16 && !algunBloqueAlcanza; lz++) {
                    for (int lx = 0; lx < 16; lx++) {
                        int bx = sx * 16 + lx;
                        int by = sy * 16 + ly;
                        int bz = sz * 16 + lz;
                        int dx = bx - ex;
                        int dy = by - ey;
                        int dz = bz - ez;
                        int dist = (int) Math.sqrt((double) (dx * dx + dy * dy + dz * dz));
                        if (dist < reach) {
                            algunBloqueAlcanza = true;
                            break;
                        }
                    }
                }
            }
            assertEquals(algunBloqueAlcanza, prePaseDiceQueAlcanza,
                    "caso " + caso + ": seccion (" + sx + "," + sy + "," + sz + ") emisor ("
                            + ex + "," + ey + "," + ez + ") reach " + reach + " dmin " + dmin);
        }
    }

    /**
     * EL CASO QUE JUSTIFICA LA OPTIMIZACION: una seccion sin emisores propios y con vecinas
     * pobres. Con 8.000 secciones y 335 con emisores (medido), la mayoria de las 27 vecinas se
     * descartan y el bucle de 4.096 muestras deja de recorrerlas. (⌒‿⌒)
     */
    @Test
    void unaSeccionVaciaDescartaLasVecinasLejanas() {
        // Emisor a 40 bloques de la seccion: con reach 15 no puede alcanzarla.
        int dmin = dminAlAabb(0, 0, 0, 40, 0, 0);
        assertEquals(25, dmin, "40 - 15 = 25 bloques al borde del AABB");
        assertFalse(dmin < 15, "un emisor a 40 bloques no entra en una seccion que empieza en 0");
    }

    /** Y el emisor pegado al borde SI entra: el pre-pase no puede ser demasiado conservador. (o_-) */
    @Test
    void unEmisorPegadoAlBordeEntra() {
        assertTrue(dminAlAabb(0, 0, 0, 16, 0, 0) < 15, "un bloque fuera del borde +x alcanza el borde");
        assertTrue(dminAlAabb(0, 0, 0, -14, 0, 0) < 15, "y por el lado -x, a 14 bloques del borde");
    }
}
