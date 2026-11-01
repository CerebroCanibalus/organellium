// [DELTA] (2026-10-31) - Module: neoforge
//
// EL GATE DEL ARBOL DEL LOD.
//
// POR QUE ESTE TEST EXISTE: el arbol se escribio con CUATRO errores de signo y de direccion (todos
// del 31-10) y NINGUNO se ve en una captura: se ven como "el LOD no baja de nivel" o como
// agujeros. Estos tests fijan las reglas del arbol para que un cambio futuro no pueda volver a
// romperlas en silencio.
//
// LAS REGLAS QUE FIJA:
//  1. Un nodo demasiado grueso se subdivide en sus 4 HIJOS (de un nivel MAS FINO).
//  2. Si un hijo falla, dibuja el PADRE (un nivel mas tosco), NO el abuelo.
//  3. Si un nodo no tiene datos, lo dibuja su padre (que si los tiene).
//  4. El plan nunca tiene un nodo y su descendiente (el corte, por construccion).
//  5. El presupuesto es POR NIVEL: lo que no cabe en su nivel lo dibuja el padre.
package team.visceral.organellium.render.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.lod.LodSeccion;

class LodArbolTest {

    /** [DELTA] (2026-10-31) LOS COSTES POR NIVEL (vertices), para las pruebas. (o_-) */
    private static final int[] COSTO = {100, 40, 20};

    /**
     * [DELTA] (2026-10-31) UNA CONSULTA FALSA: un conjunto de nodos con datos, otro de tapados y
     * una distancia por coordenadas. (o_-)
     */
    private static final class Fuente implements ArbolLod.Consulta {

        final Set<String> conDatos = new HashSet<>();
        final Set<String> tapadas = new HashSet<>();

        private static String clave(int nivel, int sx, int sz) {
            return nivel + ":" + sx + ":" + sz;
        }

        @Override
        public boolean hayDatos(int nivel, int sx, int sz) {
            return conDatos.contains(clave(nivel, sx, sz));
        }

        @Override
        public boolean tapada(int nivel, int sx, int sz) {
            return tapadas.contains(clave(nivel, sx, sz));
        }

        @Override
        public double distancia(int nivel, int sx, int sz) {
            int lado = 32 << nivel;
            return Math.hypot((sx + 0.5) * lado, (sz + 0.5) * lado);
        }

        @Override
        public int coste(int nivel, int sx, int sz) {
            return COSTO[nivel];
        }

        /** [DELTA] (2026-10-31) DEDOS LOS DATOS DE UN SUBARBOL ENTERO (nivel n y sus hijos). (o_-) */
        void conDatos(int nivel, int sx, int sz, int niveles) {
            conDatos.add(clave(nivel, sx, sz));

            if (niveles > 0) {
                for (int dx = 0; dx < 2; dx++) {
                    for (int dz = 0; dz < 2; dz++) {
                        conDatos(nivel - 1, (sx << 1) + dx, (sz << 1) + dz, niveles - 1);
                    }
                }
            }
        }
    }

    private static final double FOCAL = 453.0;

    private static long[] tope(long nivel0, long nivel1, long nivel2) {
        return new long[]{nivel0, nivel1, nivel2};
    }

    /**
     * [DELTA] (2026-10-31) EL ARBOL NUNCA DIBUJA UN NODO Y SU DESCENDIENTE (el corte por
     * construccion: un padre y su hijo no se dibujan a la vez). (o_O)
     */
    private static void sinPadreNiHijo(List<Long> nodos) {
        for (long a : nodos) {
            int na = LodSeccion.nivelDeClave(a);
            int ax = LodSeccion.sxDeClave(a);
            int az = LodSeccion.szDeClave(a);

            for (long b : nodos) {
                if (a == b) {
                    continue;
                }

                int nb = LodSeccion.nivelDeClave(b);
                int bx = LodSeccion.sxDeClave(b);
                int bz = LodSeccion.szDeClave(b);

                if (na == nb) {
                    continue;
                }

                // El mas GRUESO es el ancestro: al subirlo al nivel del fino tiene que coincidir.
                int salto = Math.abs(na - nb);
                int px;
                int pz;

                if (na > nb) {
                    px = bx >> salto;
                    pz = bz >> salto;

                    if (px != ax || pz != az) {
                        continue;
                    }
                } else {
                    px = ax >> salto;
                    pz = az >> salto;

                    if (px != bx || pz != bz) {
                        continue;
                    }
                }

                throw new AssertionError("el plan dibuja un nodo y su descendiente: "
                        + "nivel " + na + " (" + ax + "," + az + ") y nivel " + nb
                        + " (" + bx + "," + bz + ")");
            }
        }
    }

    /**
     * [DELTA] (2026-10-31) REGLA 1: un nodo demasiado grueso se subdivide en sus 4 hijos (que son
     * de un nivel MAS FINO), y el padre NO se dibuja. (o_O)
     */
    @Test
    void unNodoDemasiadoGruesoSeSubdivideEnSusHijos() {
        Fuente f = new Fuente();
        f.conDatos(2, 0, 0, 2);   // el arbol entero tiene datos

        ArbolLod.Plan plan = ArbolLod.planificar(f, FOCAL, 2,
                new int[]{0}, new int[]{0}, tope(100_000, 100_000, 100_000), null);

        assertEquals(16, plan.nodos.size(), "una raiz de nivel 2 son 4x4 columnas de nivel 0");
        assertEquals(16, plan.porNivel[0], "todas de nivel 0");
        assertEquals(0, plan.porNivel[1], "ninguna de nivel 1");
        assertEquals(0, plan.porNivel[2], "ninguna de nivel 2 (la raiz no se dibuja)");
        sinPadreNiHijo(plan.nodos);
    }

    /**
     * [DELTA] (2026-10-31) REGLA 2: si a un hijo le faltan datos, se dibuja el PADRE (un nivel mas
     * tosco), NO el abuelo. Antes el fallo subia dos niveles y un area de 128x128 se caia entera al
     * nivel mas grueso por culpa de UNA columna de 32x32. (x_x)
     */
    @Test
    void unHijoSinDatosHaceQueDibujarElPadreYNoElAbuelo() {
        Fuente f = new Fuente();
        f.conDatos(2, 0, 0, 2);

        // Se le quita los datos a UNA columna de nivel 0 (la (3,3), la ultima).
        f.conDatos.remove("0:3:3");

        ArbolLod.Plan plan = ArbolLod.planificar(f, FOCAL, 2,
                new int[]{0}, new int[]{0}, tope(100_000, 100_000, 100_000), null);

        assertEquals(0, plan.porNivel[2], "la raiz (nivel 2) NO se dibuja: el padre basta");
        assertEquals(1, plan.porNivel[1], "solo el padre de la columna sin datos (nivel 1)");
        assertEquals(12, plan.porNivel[0], "las otras 12 columnas de nivel 0 se dibujan");
        assertEquals(13, plan.nodos.size());
        sinPadreNiHijo(plan.nodos);
    }

    /**
     * [DELTA] (2026-10-31) REGLA 3: si un nodo no tiene datos, lo dibuja su padre (que si los
     * tiene). La raiz no tiene padre: si ella tampoco tiene datos, es un hueco de verdad. (o_O)
     */
    @Test
    void unNodoSinDatosLoDibujaSuPadreYLaRaizSinDatosEsUnHueco() {
        Fuente f = new Fuente();
        f.conDatos(2, 0, 0, 1);   // el nivel 2 y el 1 tienen datos; el 0 no

        ArbolLod.Plan plan = ArbolLod.planificar(f, FOCAL, 2,
                new int[]{0}, new int[]{0}, tope(100_000, 100_000, 100_000), null);

        assertEquals(4, plan.porNivel[1], "los cuatro hijos de nivel 1 se dibujan");
        assertEquals(0, plan.porNivel[0], "ninguna columna de nivel 0 (no hay datos)");
        assertEquals(0, plan.huecos.size(), "la raiz se resolvio (no hay hueco)");
        sinPadreNiHijo(plan.nodos);

        // Y ahora al reves: la raiz sin datos es un HUECO (nadie lo dibuja).
        Fuente g = new Fuente();
        g.conDatos(1, 0, 0, 1);

        ArbolLod.Plan plan2 = ArbolLod.planificar(g, FOCAL, 2,
                new int[]{0}, new int[]{0}, tope(100_000, 100_000, 100_000), null);

        assertEquals(0, plan2.nodos.size(), "nadie dibuja el area");
        assertEquals(1, plan2.huecos.size(), "y se publica como hueco");
    }

    /**
     * [DELTA] (2026-10-31) REGLA 5: EL PRESUPUESTO ES POR NIVEL. Un nodo que no cabe en su nivel
     * lo dibuja el padre (mas tosco y mas barato). (o_O)
     */
    @Test
    void unNodoQueNoCabeEnSuNivelLoDibujaElPadre() {
        Fuente f = new Fuente();
        f.conDatos(2, 0, 0, 2);

        // El nivel 0 no tiene presupuesto: los nietos no caben y los hijos se dibujan.
        ArbolLod.Plan plan = ArbolLod.planificar(f, FOCAL, 2,
                new int[]{0}, new int[]{0}, tope(0, 100_000, 100_000), null);

        assertEquals(0, plan.porNivel[0], "el nivel 0 no tiene presupuesto");
        assertEquals(4, plan.porNivel[1], "los hijos (nivel 1) se dibujan");
        assertEquals(0, plan.porNivel[2], "la raiz tampoco (el grupo entero o nada)");
        sinPadreNiHijo(plan.nodos);
    }

    /**
     * [DELTA] (2026-10-31) EL NIVEL LO DECIDE LA PANTALLA (la densidad de pixeles). (o_O)
     */
    @Test
    void elNivelLoDecideLaDensidadDePixeles() {
        // A un bloque de distancia, un bloque mide 453 pixeles: el voxel mas fino (1 bloque) se ve
        // de sobra => nivel 0.
        assertEquals(0, ArbolLod.nivelIdeal(453.0, 2));

        // A 906 bloques, un bloque mide 0,5 pixeles: el voxel de 2 bloques mide 1 pixel => nivel 1.
        assertEquals(1, ArbolLod.nivelIdeal(0.5, 2));

        // A 3.624 bloques, un bloque mide 0,125 pixeles: el voxel de 8 bloques mide 1 => nivel 3,
        // pero el nivel mas grueso que existe es el 2.
        assertEquals(2, ArbolLod.nivelIdeal(0.125, 2));
    }

    /**
     * [DELTA] (2026-10-31) EL PEDIDO DEL NIVEL 0: sin el, el arbol no baja nunca (el deposito
     * tira el nivel 0 que no se pide). (o_-)
     */
    @Test
    void alSubdividirSePideElNivel0DeLosHijos() {
        Fuente f = new Fuente();
        f.conDatos(2, 0, 0, 2);

        List<int[]> pedidos = new ArrayList<>();

        ArbolLod.planificar(f, FOCAL, 2, new int[]{0}, new int[]{0},
                tope(100_000, 100_000, 100_000),
                (bx, bz) -> pedidos.add(new int[]{bx, bz}));

        // [DELTA] (2026-10-31) 16, no 4: el pedido sale de CADA nodo de nivel 1 (que son cuatro),
        // y cada uno pide sus cuatro hijos de nivel 0. Y el pedido va ANTES de mirar si hay datos
        // (el deposito tira el nivel 0 al publicar la celda, asi que un pedido posterior llega
        // tarde). MEDIDO 31-10: con el pedido despues, `conservadas=0` y `n0Ok=0` (el nivel 0 no
        // llegaba nunca). (x_x)
        assertEquals(16, pedidos.size(), "los cuatro hijos de nivel 0 de cada hijo de nivel 1");
        assertTrue(pedidos.stream().allMatch(p -> p[0] % 32 == 0 && p[1] % 32 == 0),
                "el pedido va por el origen en BLOQUES de la celda");
    }
}
