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
     * <p>[DELTA] 2026-10-19 (noche): A = el EMISOR y B = el bloque que se ilumina. El DDA por ejes NO
     * es simetrico (la celda que se visita depende de desde donde se arranca) y el orden importa: con
     * A = el bloque, la primera celda visitada es la del PROPIO bloque => el bloque se tapa a si mismo
     * => el suelo nunca se ilumina. Con A = el emisor, la celda visitada es la de AIRE y el bloque
     * recibe la luz que le llega a su superficie.
     *
     * @param ax coordenada de bloque de MUNDO del origen (el emisor)
     * @param bx coordenada de bloque de MUNDO del destino (el bloque que se ilumina)
     */
    public static boolean occluded(Solid solid, int ax, int ay, int az, int bx, int by, int bz) {
        return occluded(solid, ax, ay, az, bx, by, bz, false);
    }

    /**
     * [DELTA] P7 (2026-10-20): EL MARCH CON LA REGLA ESTRICTA DE LA ESQUINA (el flag de A/B).
     *
     * <p>ESPEJO EXACTO de `occluded` del include `organellium_occlusion.glsl` (con el parametro
     * `strict`). El flag es el mismo en los dos lados (`OrganelliumField.STRICT_OCCLUSION`) => la sonda
     * [FieldProbe] no da desajustes por el flag.
     */
    public static boolean occluded(Solid solid, int ax, int ay, int az, int bx, int by, int bz,
            boolean strict) {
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
                // [DELTA] P7 (2026-10-20): LA REGLA ESTRICTA (el flag del A/B de la fuga). Con ella, un
                // paso de dos ejes NO pasa si CUALQUIER rozada esta solida (un muro de un bloque
                // tapa siempre, como en vanilla, donde la luz no se propaga en diagonal).
                // ESPEJO: `organellium_occlusion.glsl`.
                if (strict) {
                    if (gx || gy || gz) {
                        return true;
                    }
                    continue;
                }
                // [DELTA] 2026-10-19: LA ESQUINA, POR DIAGONAL (la regla de vanilla).
                //
                // POR QUE POR DIAGONAL Y NO "CUALQUIER PAR": cuando el paso avanza DOS ejes, la
                // recta pasa por la ARISTA que separa la celda de salida de la de entrada y roza
                // DOS celdas mas (la rozada en X y la rozada en Y). Vanilla tapa esa diagonal si SUS
                // dos celdas de lado estan opacas. La version anterior ("si CUALQUIER par de rozadas
                // esta solido => tapa") MEZCLA diagonales: la rozada en X y la rozada en Z no son la
                // misma diagonal, asi que no pueden taparse entre si. Con la regla nueva, una
                // antorcha sobre el suelo (que roza el suelo en X y en Z) NO se apaga: su diagonal
                // XY tiene una celda de lado aire => la luz pasa.
                //
                // ESPEJO: `field_bake.csh`, funcion `occluded` (misma aritmetica, mismo orden).
                boolean blocked = false;
                if (mx && my) {
                    blocked = gx && gy;               // la diagonal XY
                }
                if (mx && mz) {
                    blocked = blocked || (gx && gz);  // la diagonal XZ
                }
                if (my && mz) {
                    blocked = blocked || (gy && gz);  // la diagonal YZ
                }
                if (blocked) {
                    return true;
                }
            }
        }
        return false;
    }
}
