// [DELTA] 2026-10-19: EL MARCH DE OCLUSION DEL CAMPO DE IRRADIANCIA, en una clase aparte.
//
// QUE ES: el unico predicado de "esta linea de luz la tapa un bloque?", en ENTEROS y con la
// regla de la ESQUINA. Es el ESPEJO EXACTO de `orgTransmitencia255` del include
// `organellium_occlusion.glsl` (que comparten los cinco computes).
//
// POR QUE ESTA EN UNA CLASE APARTE (y no dentro de `OrganelliumField`): para que el test pueda
// ejercitarlo con una rejilla de mentira. La sonda `[FieldProbe]` compara el ATLAS DE LA GPU con
// el espejo de CPU: eso verifica que los dos lados dicen lo mismo, pero NO que digan lo correcto.
// Un test offline con una rejilla conocida verifica lo segundo (que la luz NO se cuela por la
// esquina y que SI travels en diagonal sobre el suelo).
//
// [DELTA] (2026-11-14) LA TRANSMITANCIA. El march ya no responde solo "pasa / no pasa": devuelve
// cuanto pasa (0..255), porque un medio bloque (una losa, una capa de nieve) ATENUA en vez de
// cortar. La version booleana se queda como envoltorio de la nueva (`transmitencia != 0`) para los
// consumidores que solo preguntan "¿esto tapa?".
//
// EL ESPEJO EN GLSL (OBLIGATORIO, a mano): `organellium_occlusion.glsl`. Si uno de los dos lados
// cambia sin el otro, la sonda `[FieldProbe]` da DESAJUSTES y el transporte parece roto cuando lo
// que esta mal es el espejo. `VoxelOcclusionTest` (el test offline) es el que se encarga de que no
// se olvide: ademas de los casos de comportamiento, comprueba que el `.glsl` tiene la MISMA regla
// escrita.
//
// LA REGLA DE LA ESQUINA (el bug que reporto el General: "la luz sigue iluminando a traves"):
// el walk por ejes es "sparse": cuando DOS ejes cruzan en el MISMO paso, la recta pasa EXACTAMENTE
// por la arista y las DOS celdas que solo roza NO se visitan => la luz se colaba entre dos paredes
// que se encuentran en una esquina. Aqui se comprueban esas celdas ROZADAS y, si DOS de ellas son
// CUBOS LLENOS, la luz NO pasa: es la regla de vanilla (hacen falta DOS vecinos opacos para tapar
// la diagonal). Con UNA sola rozada opaca la luz SI pasa (si no, un cuerpo sobre el suelo
// bloquearia toda la luz diagonal y la escena quedaria a oscuras). Un medio bloque rozado NO
// sella la diagonal: si sellara, la nieve volveria a oscurecer las esquinas. (o_-)
package team.visceral.organellium.render.lighting;

/**
 * El march de oclusion del campo de irradiancia, en enteros, con la regla de la esquina.
 *
 * <p>NO tiene estado: la opacidad se INYECTA (en produccion es la grilla de ocupacion; en el test es
 * una rejilla de mentira). Asi el mismo codigo que corre en el juego es el que se prueba.</p>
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

    /**
     * [DELTA] (2026-11-14) EL PREDICADO NUEVO: la OPACIDAD del bloque en 0..3.
     *
     * <p>Se anade al lado de {@link Solid} (y no lo reemplaza) porque el motor tiene dos preguntas
     * distintas: "¿esto tapa?" (la sombra de una entidad, el rebote) y "¿cuanto atenua?" (el
     * transporte). La segunda es la que hace que una losa no se comporte como un cubo. (o_-)</p>
     */
    public interface Opacidad {
        /** @return 0 = nada, 1 = fino, 2 = medio, 3 = cubo lleno */
        int opacidad(int bx, int by, int bz);
    }

    private VoxelOcclusion() {
    }

    /**
     * ¿La luz de A a B la tapa algun bloque?
     *
     * <p>Los extremos NO se muestrean: arranca a 1 bloque del origen y termina a 1 del destino, asi
     * un bloque solido no se sombrea a si mismo (mismo criterio que el DDA del terreno).</p>
     *
     * <p>[DELTA] 2026-10-19 (noche): A = el EMISOR y B = el bloque que se ilumina. El DDA por ejes NO
     * es simetrico (la celda que se visita depende de desde donde se arranca) y el orden importa: con
     * A = el bloque, la primera celda visitada es la del PROPIO bloque => el bloque se tapa a si mismo
     * => el suelo nunca se ilumina. Con A = el emisor, la celda visitada es la de AIRE y el bloque
     * recibe la luz que le llega a su superficie.</p>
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
     * [FieldProbe] no da desajustes por el flag.</p>
     */
    public static boolean occluded(Solid solid, int ax, int ay, int az, int bx, int by, int bz,
            boolean strict) {
        return transmitencia((x, y, z) -> solid.solid(x, y, z) ? VoxelOccupancy.OPACO
                : VoxelOccupancy.NADA, ax, ay, az, bx, by, bz, strict) == 0;
    }

    /** [DELTA] (2026-11-14) El mismo march, con el predicado de opacidad nuevo. (o_-) */
    public static boolean occluded(Opacidad opacidad, int ax, int ay, int az, int bx, int by, int bz,
            boolean strict) {
        return transmitencia(opacidad, ax, ay, az, bx, by, bz, strict) == 0;
    }

    /**
     * [DELTA] LUMINA 2.0 P3 (2026-11-18): LA PENUMBRA, EL ESPEJO DE `orgTransmitenciaCono255`.
     *
     * <p><b>POR QUE EXISTE</b>: un solo rayo por (muestra, emisor) hace que la silueta de un oclusor
     * mida EXACTAMENTE un bloque: el borde de la sombra es un escalon y el difuminado posterior tiene
     * un radio fijo, asi que la sombra se ve igual de dura cerca y lejos. Promediando la
     * transmitancia de cinco rayos (el central y cuatro a un bloque en el plano perpendicular) el
     * borde pasa a tener cinco escalones intermedios y el vertex, que interpola trilinealmente,
     * dibuja un degradado continuo.</p>
     *
     * <p><b>EL PLANO PERPENDICULAR se elige por el EJE DOMINANTE del rayo</b>, con las MISMAS
     * comparaciones que el shader: si aqui se eligiera otro plano, la sonda `[FieldProbe]` daria
     * DESAJUSTES en todas las muestras con silueta y el transporte pareceria roto.</p>
     *
     * <p><b>LOS DESPLAZAMIENTOS VAN EN LA FUENTE, NO EN LA MUESTRA</b>: desplazar el destino un
     * bloque es un difuminado espacial mas (la desviacion en el oclusor es `f` bloques, menos de uno,
     * y el DDA entero se la come: landmine 113). Desplazar la fuente es un CONO: los rayos divergen y
     * la desviacion en el oclusor es `1 - f` bloques, asi que la penumbra sale ancha donde el oclusor
     * esta cerca de la fuente y estrecha sobre la superficie. Es el caso fisico de una fuente con
     * tamano, y es lo que hace que la sombra de un muro lejano no se vea igual de dura que la de un
     * bloque pegado a la antorcha.</p>
     */
    public static int transmitenciaCono(Opacidad opacidad, int ax, int ay, int az,
            int bx, int by, int bz, boolean strict) {
        int adx = Math.abs(bx - ax);
        int ady = Math.abs(by - ay);
        int adz = Math.abs(bz - az);
        int o1x = 0;
        int o1y = 0;
        int o1z = 0;
        int o2x = 0;
        int o2y = 0;
        int o2z = 0;
        if (ady >= adx && ady >= adz) {
            o1x = 1;
            o2z = 1;
        } else if (adx >= adz) {
            o1y = 1;
            o2z = 1;
        } else {
            o1y = 1;
            o2x = 1;
        }
        // [DELTA] LUMINA 2.0 P3-fix (2026-11-18): UNA FUENTE DENTRO DE UN SOLIDO NO CUENTA.
        //
        // MEDIDO con el cono: el anillo del borde del lago de lava salia 11 % mas oscuro que sin el
        // (luma 89,8 contra 100,9) porque un desplazamiento de un bloque cae dentro del suelo o de una
        // pilastra: el rayo arranca dentro del cubo, el DDA solo salta la primera celda y el camino
        // cruza el propio solido => transmitancia 0 => el promedio baja un 20 % sin que haya nada
        // delante de la fuente. Los rayos desplazados que caen en un cubo lleno no cuentan (ni en la
        // suma ni en el divisor). El CENTRAL siempre cuenta: el bloque del emisor puede ser solido y
        // su luz sale igual. ESPEJO EXACTO de `orgTransmitenciaCono255`.
        long total = transmitencia(opacidad, ax, ay, az, bx, by, bz, strict);
        long n = 1L;
        int[][] desplazados = {
                {ax + o1x, ay + o1y, az + o1z},
                {ax - o1x, ay - o1y, az - o1z},
                {ax + o2x, ay + o2y, az + o2z},
                {ax - o2x, ay - o2y, az - o2z}};
        for (int[] d : desplazados) {
            if (opacidad.opacidad(d[0], d[1], d[2]) >= VoxelOccupancy.OPACO) {
                continue;
            }
            total += transmitencia(opacidad, d[0], d[1], d[2], bx, by, bz, strict);
            n++;
        }
        return (int) (total / n);
    }

    /**
     * [DELTA] (2026-11-14) LA TRANSMITANCIA DE A A B, EN 0..255.
     *
     * <p>ESPEJO EXACTO de `orgTransmitencia255` del include compartido: mismo walk por ejes, mismos
     * enteros, mismos extremos NO muestreados, misma regla de la esquina y misma aritmetica de punto
     * fijo. Si los dos lados se separan, el horneado de la GPU y su referencia de CPU dejan de
     * coincidir y la sonda da DESAJUSTES que no son de transporte. (o_O)</p>
     *
     * @return 255 = la luz pasa entera; 0 = un cubo lleno la corta; en medio, la atenuacion de los
     *         medios bloques que cruza (losa = la mitad, capa de nieve = ~91 %)
     */
    public static int transmitencia(Opacidad opacidad, int ax, int ay, int az, int bx, int by, int bz,
            boolean strict) {
        int dx = bx - ax;
        int dy = by - ay;
        int dz = bz - az;
        int adx = Math.abs(dx);
        int ady = Math.abs(dy);
        int adz = Math.abs(dz);
        int steps = Math.max(adx, Math.max(ady, adz));
        if (steps <= 1) {
            return 255;                 // demasiado cerca para que algo se interponga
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
        int t = 255;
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
            int codigo = opacidad.opacidad(px, py, pz);
            if (codigo != VoxelOccupancy.NADA) {
                t = t * VoxelOccupancy.TRANSMITANCIA[codigo] / 255;
                if (t == 0) {
                    return 0;           // cubo lleno: la luz muere aqui
                }
            }
            // [DELTA] 2026-10-19: LA ESQUINA. Si el paso avanzo dos o tres ejes, la recta paso por
            // una arista (o por un punto) y hay celdas que SOLO rozo. Con dos de ellas CUBO LLENO,
            // la luz no pasa (la regla de vanilla para la diagonal).
            int mov = (mx ? 1 : 0) + (my ? 1 : 0) + (mz ? 1 : 0);
            if (mov >= 2) {
                boolean gx = false;
                boolean gy = false;
                boolean gz = false;
                if (mx) {
                    gx = opacidad.opacidad(px, oy, oz) >= VoxelOccupancy.OPACO;
                }
                if (my) {
                    gy = opacidad.opacidad(ox, py, oz) >= VoxelOccupancy.OPACO;
                }
                if (mz) {
                    gz = opacidad.opacidad(ox, oy, pz) >= VoxelOccupancy.OPACO;
                }
                // [DELTA] P7 (2026-10-20): LA REGLA ESTRICTA (el flag del A/B de la fuga). Con ella,
                // un paso de dos ejes NO pasa si CUALQUIER rozada esta tapada (un muro de un bloque
                // tapa siempre, como en vanilla, donde la luz no se propaga en diagonal).
                // ESPEJO: `organellium_occlusion.glsl`.
                if (strict) {
                    if (gx || gy || gz) {
                        return 0;
                    }
                    continue;
                }
                // [DELTA] 2026-10-19: LA ESQUINA, POR DIAGONAL (la regla de vanilla).
                //
                // POR QUE POR DIAGONAL Y NO "CUALQUIER PAR": cuando el paso avanza DOS ejes, la
                // recta pasa por la ARISTA que separa la celda de salida de la de entrada y roza
                // DOS celdas mas. Vanilla tapa esa diagonal si SUS dos celdas de lado estan opacas.
                // La version anterior ("si CUALQUIER par de rozadas esta solido => tapa") MEZCLABA
                // diagonales: la rozada en X y la rozada en Z no son la misma diagonal, asi que no
                // pueden taparse entre si. Con la regla nueva, una antorcha sobre el suelo (que roza
                // el suelo en X y en Z) NO se apaga: su diagonal XY tiene una celda de lado aire =>
                // la luz pasa.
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
                    return 0;
                }
            }
        }
        return t;
    }
}