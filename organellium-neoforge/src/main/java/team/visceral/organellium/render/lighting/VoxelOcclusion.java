// [DELTA] 2026-10-19: EL MARCH DE OCLUSION DEL CAMPO DE IRRADIANCIA, en una clase aparte.
//
// QUE ES: el unico predicado de "esta linea de luz la tapa un bloque?", en ENTEROS y con la
// regla de la ESQUINA. Es el ESPEJO EXACTO de `occluded` del compute `field_bake.csh`.
//
// POR QUE ESTA EN UNA CLASE APARTE (y no dentro de `OrganelliumField`): para que el test pueda
// ejercitarlo con una rejilla de mentira. La sonda `[FieldProbe]` compara el ATLAS DE LA GPU con
// el espejo de CPU: eso verifica que los dos lados dicen lo mismo, pero NO que digan lo correcto.
// Un test offline con una rejilla conocida verifica lo segundo (que la luz NO se cuela por la
// esquina y que SI travels en diagonal sobre el suelo).
//
// EL ESPEJO EN GLSL (OBLIGATORIO, a mano): `field_bake.csh`, funcion `occluded`. Si uno de los dos
// lados cambia sin el otro, la sonda `[FieldProbe]` da DESAJUSTES y el transporte parece roto cuando
// lo que esta mal es el espejo. `VoxelOcclusionTest` (el test offline) es el que se encarga de que
// no se olvide: ademas de los casos de comportamiento, comprueba que el `.csh` tiene la MISMA regla
// escrita.
//
// LA REGLA DE LA ESQUINA (el bug que reporto el General: "la luz sigue iluminando a traves"):
// el walk por ejes es "sparse": cuando DOS ejes cruzan en el MISMO paso, la recta pasa EXACTAMENTE
// por la arista y las DOS celdas que solo roza NO se visitan => la luz se colaba entre dos paredes
// que se encuentran en una esquina. Aqui se comprueban esas celdas ROZADAS y, si DOS de ellas estan
// solidas, la luz NO pasa: es la regla de vanilla (hacen falta DOS vecinos opacos para tapar la
// diagonal). Con UNA sola rozada solida la luz SI pasa (si no, un cuerpo sobre el suelo bloquearia
// toda la luz diagonal y la escena quedaria a oscuras).
package team.visceral.organellium.render.lighting;

/**
 * El march de oclusion del campo de irradiancia, en enteros, con la regla de la esquina.
 *
 * <p>NO tiene estado: la solidez se INYECTA (en produccion es la grilla de ocupacion; en el test es
 * una rejilla de mentira). Asi el mismo codigo que corre en el juego es el que se prueba.
 */
public final class VoxelOcclusion {

    /** El predicado de solidez: "¿este bloque tapa la luz?". */
    public interface Solid {
        /**
         * @param bx coordenada de bloque de MUNDO
         * @return {@code true} si el bloque es solido (tapa la luz)
         */
        boolean solid(int bx, int by, int bz);
    }

    private VoxelOcclusion() {
    }

    /**
     * ¿La luz de A a B la tapa algun bloque?
     *
     * <p>Los extremos NO se muestrean: arranca a 1 bloque del origen y termina a 1 del destino, asi
     * un bloque solido no se sombrea a si mismo (mismo criterio que el DDA del terreno).
     *
     * @param ax coordenada de bloque de MUNDO del origen
     * @param bx coordenada de bloque de MUNDO del destino
     */
    public static boolean occluded(Solid solid, int ax, int ay, int az, int bx, int by, int bz) {
        int dx = bx - ax;
        int dy = by - ay;
        int dz = bz - az;
        int adx = Math.abs(dx);
        int ady = Math.abs(dy);
        int adz = Math.abs(dz);
        int steps = Math.max(adx, Math.max(ady, adz));
        if (steps <= 1) {
            return false;                   // demasiado cerca para que algo se interponga
        }
        int px = ax;
        int py = ay;
        int pz = az;
        int sx = Integer.signum(dx);
        int sy = Integer.signum(dy);
        int sz = Integer.signum(dz);
        int accx = 0;
        int accy = 0;
        int accz = 0;
        for (int i = 1; i < steps; i++) {
            // [DELTA] 2026-10-19: la celda DE LA QUE SE SALE (para las celdas rozadas).
            int ox = px;
            int oy = py;
            int oz = pz;
            accx += adx;
            accy += ady;
            accz += adz;
            boolean mx = accx >= steps;
            boolean my = accy >= steps;
            boolean mz = accz >= steps;
            if (mx) {
                px += sx;
                accx -= steps;
            }
            if (my) {
                py += sy;
                accy -= steps;
            }
            if (mz) {
                pz += sz;
                accz -= steps;
            }
            if (solid.solid(px, py, pz)) {
                return true;
            }
            // [DELTA] 2026-10-19: LA ESQUINA. Si el paso avanzo dos o tres ejes, la recta paso por una
            // arista (o por un punto) y hay celdas que SOLO rozó. Con dos de ellas solidas, la luz no
            // pasa (la regla de vanilla para la diagonal).
            int mov = (mx ? 1 : 0) + (my ? 1 : 0) + (mz ? 1 : 0);
            if (mov >= 2) {
                boolean gx = false;
                boolean gy = false;
                boolean gz = false;
                if (mx) {
                    gx = solid.solid(px, oy, oz);
                }
                if (my) {
                    gy = solid.solid(ox, py, oz);
                }
                if (mz) {
                    gz = solid.solid(ox, oy, pz);
                }
                boolean blocked = false;
                if (gx) {
                    blocked = gy || gz;
                } else if (gy) {
                    blocked = gz;
                }
                if (blocked) {
                    return true;
                }
            }
        }
        return false;
    }
}
