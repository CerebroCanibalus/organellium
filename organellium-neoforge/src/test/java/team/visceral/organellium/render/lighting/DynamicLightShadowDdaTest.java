// [DELTA] Organellium (2026-10-19) - Module: neoforge
//
// GATE DE ALGORITMO de la SOMBRA DE LA LUZ DINAMICA por pixel (el DDA exacto de
// `assets/vulkanmod/shaders/include/organellium_shadow.glsl`).
//
// POR QUE UN ESPEJO EN CPU Y NO UN TEST DEL SHADER: los shaders se compilan en runtime, asi que un
// error de GLSL aparece al lanzar el cliente (y el cliente no se puede lanzar en el flujo de
// verificacion). Este test es el espejo del ALGORITMO en Java: no prueba el GLSL (eso lo prueba
// `FieldShadersCompileTest`, que compila con shaderc), prueba que el ALGORITMO hace lo que dice.
//
// QUE PROVE (con numeros, no con opiniones):
//   1. El DDA NO SE SALTA ninguna celda: toda celda que el rayo atraviesa con longitud > 0 esta en
//      el conjunto visitado. Esta era la CAUSA del reporte del General ("circulos cortados", "la
//      sombra se proyecta hacia fuera muy pronunciada"): el paso FIJO de 1 bloque se saltaba celdas y
//      desplazaba la arista de la sombra en la rejilla de bloques.
//   2. La PENUMBRA: una pared opaca NO deja pasar luz (visibilidad 0) y un rayo que solo roza una
//      esquina NO la tapa (visibilidad ~1) => el borde de la sombra es un GRADIENTE, no un escalon.
//   3. La REGLA DE LA ESQUINA (el espejo de `OrganelliumField.occluded` y de `field_bake.csh`): dos
//      celdas rozadas solidas => la luz no pasa por la diagonal.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Espejo en CPU del DDA de la sombra (Amanatides-Woo + penumbra).
 *
 * <p>Las constantes son las MISMAS que las del GLSL ({@code ORG_SHADOW_MARGIN}, {@code ORG_SHADOW_CORE},
 * {@code ORG_SHADOW_SOFT}, {@code ORG_SHADOW_MAX_CELLS}, {@code ORG_SHADOW_TIE_EPS}). Si se cambia una
 * hay que cambiar la otra: este test es la RED de seguridad del algoritmo, no del texto.</p>
 */
class DynamicLightShadowDdaTest {

    private static final double MARGIN = 1.0;
    private static final double PENUMBRA = 0.15;
    private static final int MAX_CELLS = 96;
    private static final double TIE_EPS = 1.0e-5;

    /** Un bloque solido: la predicado de la grilla de ocupacion. */
    private interface Solid {
        boolean isSolid(int x, int y, int z);
    }

    /** El resultado de la marcha: la sombra (0 = luz, 1 = sombra total) y las celdas visitadas. */
    private static final class Trace {
        double shadow;
        double rayLen;
        final List<int[]> visited = new ArrayList<>();
    }

    // --- EL ESPEJO DEL GLSL ---------------------------------------------------------------

    /**
     * La sombra de UNA celda solida: 1 = sombra total, 0 = sin sombra.
     *
     * <p>Espejo de {@code orgShadowCellBlock} del GLSL: la distancia perpendicular al CENTRO del
     * bloque ({@code d}) contra la distancia del centro hasta la SILUETA del cubo en la direccion de
     * ese desfase ({@code sil = 0.5 * (|ux|+|uy|+|uz|)}).</p>
     */
    private static double cellBlock(double[] o, double[] dir, double len, double[] center) {
        double vx = center[0] - o[0];
        double vy = center[1] - o[1];
        double vz = center[2] - o[2];
        double t = clamp(vx * dir[0] + vy * dir[1] + vz * dir[2], 0.0, len);
        double px = center[0] - (o[0] + dir[0] * t);
        double py = center[1] - (o[1] + dir[1] * t);
        double pz = center[2] - (o[2] + dir[2] * t);
        double d = Math.sqrt(px * px + py * py + pz * pz);
        if (d < 1.0e-4) {
            return 1.0;
        }
        double ux = px / d;
        double uy = py / d;
        double uz = pz / d;
        double sil = 0.5 * (Math.abs(ux) + Math.abs(uy) + Math.abs(uz));
        return 1.0 - smoothstep(sil - PENUMBRA, sil, d);
    }

    private static double smoothstep(double edge0, double edge1, double x) {
        double t = clamp((x - edge0) / (edge1 - edge0), 0.0, 1.0);
        return t * t * (3.0 - 2.0 * t);
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /**
     * La marcha. Devuelve la sombra (0 = sin sombra, 1 = sombra total) y deja en {@code outVisited}
     * las celdas que el rayo atraviesa con longitud > 0.
     */
    private static Trace trace(double[] from, double[] to, Solid solid) {
        Trace out = new Trace();
        double dx = to[0] - from[0];
        double dy = to[1] - from[1];
        double dz = to[2] - from[2];
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        out.rayLen = len;
        if (len <= 2.0 * MARGIN) {
            return out;
        }
        double[] dir = {dx / len, dy / len, dz / len};
        double[] p0 = {from[0] + dir[0] * MARGIN, from[1] + dir[1] * MARGIN, from[2] + dir[2] * MARGIN};
        double segLen = len - 2.0 * MARGIN;

        double[] cell = {Math.floor(p0[0]), Math.floor(p0[1]), Math.floor(p0[2])};
        double[] sgn = {Math.signum(dir[0]), Math.signum(dir[1]), Math.signum(dir[2])};
        double[] tDelta = {1.0e30, 1.0e30, 1.0e30};
        double[] tMax = {1.0e30, 1.0e30, 1.0e30};
        for (int a = 0; a < 3; a++) {
            if (Math.abs(dir[a]) > 1.0e-8) {
                tDelta[a] = 1.0 / Math.abs(dir[a]);
                double edge = cell[a] + (sgn[a] > 0.0 ? 1.0 : 0.0);
                tMax[a] = (edge - p0[a]) / dir[a];
            }
        }

        double blocked = 0.0;
        double tCur = 0.0;
        for (int i = 0; i < MAX_CELLS; i++) {
            double tEdge = Math.min(tMax[0], Math.min(tMax[1], tMax[2]));
            double tNext = Math.min(tEdge, segLen);
            if (tCur >= segLen) {
                break;
            }
            if (tNext > tCur) {
                out.visited.add(new int[]{(int) cell[0], (int) cell[1], (int) cell[2]});
                if (solid.isSolid((int) cell[0], (int) cell[1], (int) cell[2])) {
                    double b = cellBlock(from, dir, len,
                            new double[]{cell[0] + 0.5, cell[1] + 0.5, cell[2] + 0.5});
                    if (b > blocked) {
                        blocked = b;
                        if (blocked >= 1.0) {
                            break;
                        }
                    }
                }
            }
            if (tNext >= segLen) {
                break;
            }
            boolean tieX = (tMax[0] - tEdge) <= TIE_EPS * Math.max(1.0, tEdge);
            boolean tieY = (tMax[1] - tEdge) <= TIE_EPS * Math.max(1.0, tEdge);
            boolean tieZ = (tMax[2] - tEdge) <= TIE_EPS * Math.max(1.0, tEdge);
            if ((tieX ? 1 : 0) + (tieY ? 1 : 0) + (tieZ ? 1 : 0) >= 2) {
                boolean gx = tieX && solid.isSolid((int) (cell[0] + sgn[0]), (int) cell[1], (int) cell[2]);
                boolean gy = tieY && solid.isSolid((int) cell[0], (int) (cell[1] + sgn[1]), (int) cell[2]);
                boolean gz = tieZ && solid.isSolid((int) cell[0], (int) cell[1], (int) (cell[2] + sgn[2]));
                if ((gx && gy) || (gx && gz) || (gy && gz)) {
                    out.shadow = 1.0;
                    return out;
                }
            }
            if (tMax[0] <= tMax[1] && tMax[0] <= tMax[2]) {
                cell[0] += sgn[0];
                tMax[0] += tDelta[0];
            } else if (tMax[1] <= tMax[2]) {
                cell[1] += sgn[1];
                tMax[1] += tDelta[1];
            } else {
                cell[2] += sgn[2];
                tMax[2] += tDelta[2];
            }
            tCur = tNext;
        }
        out.shadow = blocked;
        return out;
    }

    // --- LA REFERENCIA (cuantas celdas atraviesa el rayo, EXACTAS) ---------------------------

    /**
     * El intervalo [t0, t1] (normalizado 0..1) en el que el segmento p0->p1 esta dentro de la celda,
     * o null si no la toca. Es el metodo de slabs (la interseccion segmento/caja exacta).
     */
    private static double[] segmentBox(double[] p0, double[] p1, int[] cell) {
        double tmin = 0.0;
        double tmax = 1.0;
        for (int a = 0; a < 3; a++) {
            double lo = cell[a];
            double hi = cell[a] + 1.0;
            double d = p1[a] - p0[a];
            if (Math.abs(d) < 1.0e-12) {
                if (p0[a] < lo || p0[a] > hi) {
                    return null;
                }
            } else {
                double t1 = (lo - p0[a]) / d;
                double t2 = (hi - p0[a]) / d;
                if (t1 > t2) {
                    double tmp = t1;
                    t1 = t2;
                    t2 = tmp;
                }
                tmin = Math.max(tmin, t1);
                tmax = Math.min(tmax, t2);
                if (tmin > tmax) {
                    return null;
                }
            }
        }
        return new double[]{tmin, tmax};
    }

    // --- LOS GATES ---------------------------------------------------------------------------

    /**
     * GATE 1: el DDA no se salta NINGUNA celda que el rayo atraviesa.
     *
     * <p>Es la propiedad que arregla el reporte del General: con el paso fijo de 1 bloque el rayo se
     * saltaba celdas y la arista de la sombra caia en la rejilla ("circulos cortados", sombra que se
     * expande hacia fuera).</p>
     */
    @Test
    void ddaVisitsEveryCellTheRayCrosses() {
        Random rnd = new Random(20261019L);
        Solid none = (x, y, z) -> false;
        for (int trial = 0; trial < 400; trial++) {
            double[] from = {rnd.nextDouble() * 20.0 - 10.0, rnd.nextDouble() * 20.0 - 10.0,
                    rnd.nextDouble() * 20.0 - 10.0};
            double[] to = {rnd.nextDouble() * 20.0 - 10.0, rnd.nextDouble() * 20.0 - 10.0,
                    rnd.nextDouble() * 20.0 - 10.0};
            double dx = to[0] - from[0];
            double dy = to[1] - from[1];
            double dz = to[2] - from[2];
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len <= 2.0 * MARGIN + 0.5) {
                continue;
            }
            double[] dir = {dx / len, dy / len, dz / len};
            double[] p0 = {from[0] + dir[0] * MARGIN, from[1] + dir[1] * MARGIN, from[2] + dir[2] * MARGIN};
            double[] p1 = {to[0] - dir[0] * MARGIN, to[1] - dir[1] * MARGIN, to[2] - dir[2] * MARGIN};

            Trace tr = trace(from, to, none);
            Set<Long> visited = new HashSet<>();
            for (int[] c : tr.visited) {
                visited.add(key(c[0], c[1], c[2]));
            }
            // La referencia: TODAS las celdas que el segmento atraviesa con longitud > 0.
            int lo = (int) Math.floor(Math.min(p0[0], p1[0])) - 1;
            int hi = (int) Math.floor(Math.max(p0[0], p1[0])) + 1;
            int lo2 = (int) Math.floor(Math.min(p0[1], p1[1])) - 1;
            int hi2 = (int) Math.floor(Math.max(p0[1], p1[1])) + 1;
            int lo3 = (int) Math.floor(Math.min(p0[2], p1[2])) - 1;
            int hi3 = (int) Math.floor(Math.max(p0[2], p1[2])) + 1;
            for (int x = lo; x <= hi; x++) {
                for (int y = lo2; y <= hi2; y++) {
                    for (int z = lo3; z <= hi3; z++) {
                        double[] hit = segmentBox(p0, p1, new int[]{x, y, z});
                        if (hit == null || hit[1] - hit[0] <= 1.0e-6) {
                            continue;               // no la atraviesa (o solo la roza)
                        }
                        assertTrue(visited.contains(key(x, y, z)),
                                "el DDA se salto la celda (" + x + "," + y + "," + z + ")");
                    }
                }
            }
        }
    }

    /** GATE 2: una PARED es opaca (no deja pasar luz). */
    @Test
    void wallBlocksTheLight() {
        Solid wall = (x, y, z) -> (x == 0 && y == 0 && z == 2);
        Trace tr = trace(new double[]{0.5, 0.5, 0.0}, new double[]{0.5, 0.5, 6.0}, wall);
        assertEquals(1.0, tr.shadow, 1.0e-9, "la pared tiene que tapar la luz");
    }

    /** GATE 2b: sin bloqueador, la luz pasa ENTERA (identico a antes: nada se apaga). */
    @Test
    void withoutBlockerTheLightIsUntouched() {
        Trace tr = trace(new double[]{0.5, 0.5, 0.0}, new double[]{0.5, 0.5, 6.0},
                (x, y, z) -> false);
        assertEquals(0.0, tr.shadow, 1.0e-9, "sin bloqueador no hay sombra");
    }

    /**
     * GATE 3 (la PENUMBRA): un rayo que solo ROZA una esquina del bloque no lo tapa.
     *
     * <p>El bloque es el cubo [0,1]^3. El rayo por (1.05, 1.05) ni lo toca (no hay sombra) y el rayo
     * por (0.99, 0.99), que lo cruza por la ESQUINA, deja una sombra PARCIAL: la esquina esta en la
     * silueta del bloque, y en la silueta el borde de la sombra es, por definicion, blando.</p>
     */
    @Test
    void grazingTheCornerDoesNotBlockTheLight() {
        Solid block = (x, y, z) -> (x == 0 && y == 0 && z == 0);
        Trace miss = trace(new double[]{1.05, 1.05, -3.0}, new double[]{1.05, 1.05, 3.0}, block);
        assertEquals(0.0, miss.shadow, 1.0e-9, "un rayo que no toca el bloque no hace sombra");
        Trace clip = trace(new double[]{0.99, 0.99, -3.0}, new double[]{0.99, 0.99, 3.0}, block);
        assertTrue(clip.shadow < 0.2,
                "un rayo que solo cruza la ESQUINA no puede tapar la luz (sombra=" + clip.shadow + ")");
    }

    /**
     * GATE 3b (la PENUMBRA): el rayo que pasa por el MEDIO del bloque lo tapa ENTERO, y el que pasa
     * a 0.30 del centro tambien (el interior del bloque es opaco: la luz NO atraviesa paredes).
     *
     * <p>A 0.45 del centro (dentro de la banda de penumbra) la sombra ya es PARCIAL: ese es el
     * precio del gradiente, y por eso la banda es una perilla (ORG_SHADOW_PENUMBRA).</p>
     */
    @Test
    void passingThroughTheBlockBlocksTheLight() {
        Solid block = (x, y, z) -> (x == 0 && y == 0 && z == 0);
        Trace middle = trace(new double[]{0.5, 0.5, -3.0}, new double[]{0.5, 0.5, 3.0}, block);
        assertEquals(1.0, middle.shadow, 1.0e-9, "por el medio del bloque = sombra total");
        Trace inner = trace(new double[]{0.8, 0.5, -3.0}, new double[]{0.8, 0.5, 3.0}, block);
        assertEquals(1.0, inner.shadow, 1.0e-9, "a 0.3 del centro = sombra total (la pared es opaca)");
        Trace band = trace(new double[]{0.95, 0.5, -3.0}, new double[]{0.95, 0.5, 3.0}, block);
        assertTrue(band.shadow > 0.05 && band.shadow < 1.0,
                "en la banda de penumbra la sombra es PARCIAL (sombra=" + band.shadow + ")");
    }

    /**
     * GATE 4: la sombra es MONOTONA en el desplazamiento del rayo (es un gradiente, no un escalon).
     *
     * <p>Con el modelo binario ("ocluido =&gt; k = 0") este test fallaba: la visibilidad saltaba de
     * 1 a 0 de golpe. Con la penumbra hay valores intermedios =&gt; el borde es un GRADIENTE. Y el
     * gradiente se CIERRA en la silueta (a 1.0 del centro, el rayo ya no cruza el bloque).</p>
     */
    @Test
    void theShadowEdgeIsAGradientNotAStep() {
        Solid block = (x, y, z) -> (x == 0 && y == 0 && z == 0);
        double previous = -1.0;
        int intermedios = 0;
        for (double off = 0.5; off <= 0.999; off += 0.005) {
            Trace tr = trace(new double[]{off, 0.5, -3.0}, new double[]{off, 0.5, 3.0}, block);
            double vis = 1.0 - tr.shadow;
            assertTrue(vis >= previous - 1.0e-9,
                    "la visibilidad tiene que crecer al alejarse del bloque (off=" + off + ")");
            if (vis > 0.02 && vis < 0.98) {
                intermedios++;
            }
            previous = vis;
        }
        assertTrue(intermedios >= 10,
                "el borde de la sombra tiene que ser un GRADIENTE (valores intermedios=" + intermedios + ")");
    }

    /**
     * GATE 5 (la REGLA DE LA ESQUINA): dos celdas rozadas solidas =&gt; la luz NO pasa por la
     * diagonal. Es la MISMA regla que `OrganelliumField.occluded` (Java) y `field_bake.csh`.
     *
     * <p>El rayo va por la diagonal del plano XY y pasa por la arista que comparten (0,0,0) y
     * (1,1,0): las dos celdas rozadas (1,0,0) y (0,1,0) estan solidas =&gt; la luz no se cuela.</p>
     */
    @Test
    void twoSolidGrazedCellsBlockTheDiagonal() {
        Solid corner = (x, y, z) -> (x == 1 && y == 0 && z == 0) || (x == 0 && y == 1 && z == 0);
        Trace tr = trace(new double[]{-1.5, -1.5, 0.5}, new double[]{3.5, 3.5, 0.5}, corner);
        assertEquals(1.0, tr.shadow, 1.0e-9, "la luz no puede pasar por la esquina de dos solidos");
    }

    /** GATE 5b: con UNA sola celda rozada solida la luz SI pasa (si no, el suelo se apaga entero). */
    @Test
    void oneSolidGrazedCellLetsTheLightThrough() {
        Solid corner = (x, y, z) -> (x == 1 && y == 0 && z == 0);
        Trace tr = trace(new double[]{-1.5, -1.5, 0.5}, new double[]{3.5, 3.5, 0.5}, corner);
        assertTrue(tr.shadow < 0.999,
                "una sola rozada solida no puede apagar la luz (sombra=" + tr.shadow + ")");
    }

    /** GATE 6: el rayo NO se sombra a si mismo (el fragmento esta SOBRE un bloque solido). */
    @Test
    void theFragmentDoesNotShadowItself() {
        Solid ground = (x, y, z) -> (y == 0);
        // el fragmento esta DENTRO del bloque de suelo (y = 0) y la fuente 4 bloques mas arriba:
        // sin el margen de 1 bloque, el rayo empezaria dentro del suelo y TODO el suelo se
        // sombrearia a si mismo.
        Trace tr = trace(new double[]{0.5, 0.5, 0.5}, new double[]{0.5, 4.5, 0.5}, ground);
        assertEquals(0.0, tr.shadow, 1.0e-9, "el bloque del fragmento no puede sombrearlo");
    }

    private static long key(int x, int y, int z) {
        return ((long) x << 40) | ((long) y << 20) | (long) z;
    }
}
