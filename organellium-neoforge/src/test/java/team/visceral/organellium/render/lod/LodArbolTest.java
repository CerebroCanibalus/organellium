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

        /**
         * [DELTA] (2026-10-31) LA COBERTURA MEDIDA (pixeles por nodo). Vacia = sin medida, que es
         * el caso de una celda fuera del frustum (y entonces manda la formula geometrica). (o_-)
         */
        final java.util.Map<String, Double> cobertura = new java.util.HashMap<>();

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

        /** [DELTA] (2026-10-31) Los nodos cubiertos A MEDIAS por los chunks reales. (o_-) */
        final Set<String> parciales = new HashSet<>();

        @Override
        public boolean parcial(int nivel, int sx, int sz) {
            return parciales.contains(clave(nivel, sx, sz));
        }

        /** [DELTA] (2026-10-31) Marca el arbol ENTERO como cubierto a medias. (o_-) */
        void parcialArbol(int nivel, int sx, int sz, int niveles) {
            parciales.add(clave(nivel, sx, sz));

            if (niveles > 0) {
                for (int dx = 0; dx < 2; dx++) {
                    for (int dz = 0; dz < 2; dz++) {
                        parcialArbol(nivel - 1, (sx << 1) + dx, (sz << 1) + dz, niveles - 1);
                    }
                }
            }
        }

        /** [DELTA] (2026-11-14) La cobertura MEDIDA de este nodo (0 = sin medida). (o_-) */
        @Override
        public double coberturaPx(int nivel, int sx, int sz) {
            Double v = cobertura.get(clave(nivel, sx, sz));

            return v == null ? 0.0 : v;
        }

        /**
         * [DELTA] (2026-11-14) LA PRIORIDAD DEL NODO: el area que ocupa en pantalla (px^2). Es lo
         * que ordena el reparto de la arena. Vacia = sin medida = el arbol ordena por distancia.
         * (o_-)
         */
        final java.util.Map<String, Double> prioridades = new java.util.HashMap<>();

        @Override
        public double prioridad(int nivel, int sx, int sz) {
            Double v = prioridades.get(clave(nivel, sx, sz));

            return v == null ? 0.0 : v;
        }

        /** [DELTA] (2026-10-31) Pone la MISMA cobertura medida a un subarbol entero. (o_-) */
        void medir(int nivel, int sx, int sz, int niveles, double px) {
            cobertura.put(clave(nivel, sx, sz), px);

            if (niveles > 0) {
                for (int dx = 0; dx < 2; dx++) {
                    for (int dz = 0; dz < 2; dz++) {
                        medir(nivel - 1, (sx << 1) + dx, (sz << 1) + dz, niveles - 1, px);
                    }
                }
            }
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

    /**
     * [DELTA] (2026-10-31) LA COBERTURA MEDIDA MANDA SOBRE LA DISTANCIA.
     *
     * <p>Mismo arbol, misma distancia, misma camara: lo UNICO que cambia es el area que la GPU midio
     * en pantalla. Si la medida no decidiera el nivel, los dos planes saldrian iguales. Y ese es
     * justo el punto: la formula `focal / distancia` no ve el escorzo (una celda vista de canto
     * ocupa menos pixeles de los que dice su distancia) ni la proyeccion del frame. (o_O)</p>
     */
    @Test
    void laCoberturaMedidaMandaSobreLaDistancia() {
        // 1. El nodo mide CUATRO PIXELES de lado: a 128 bloques de lado son 0,03 px por bloque, o
        //    sea que el voxel mas fino mide una treintava parte de un pixel. Se dibuja el nodo
        //    ENTERO al nivel mas grueso: gastar nivel 0 ahi seria tirar la arena. (o_-)
        Fuente chica = new Fuente();
        chica.conDatos(2, 0, 0, 2);
        chica.medir(2, 0, 0, 2, 4.0);

        ArbolLod.Plan planChico = ArbolLod.planificar(chica, FOCAL, 2,
                new int[]{0}, new int[]{0}, tope(100_000, 100_000, 100_000), null);

        assertEquals(1, planChico.nodos.size(), "un solo nodo");
        assertEquals(1, planChico.porNivel[2], "el nodo ENTERO al nivel mas grueso");
        assertEquals(0, planChico.porNivel[0], "cero columnas finas (no se ven)");

        // 2. El MISMO nodo medido a 4.096 pixeles de lado: 32 px por bloque, o sea que hasta el
        //    voxel de 1 bloque se ve. Se subdivide hasta el nivel 0. (o_O)
        Fuente grande = new Fuente();
        grande.conDatos(2, 0, 0, 2);
        grande.medir(2, 0, 0, 2, 4096.0);

        ArbolLod.Plan planGrande = ArbolLod.planificar(grande, FOCAL, 2,
                new int[]{0}, new int[]{0}, tope(100_000, 100_000, 100_000), null);

        assertEquals(16, planGrande.porNivel[0], "16 columnas de nivel 0");
        assertEquals(0, planGrande.porNivel[2], "la raiz no se dibuja");
        sinPadreNiHijo(planGrande.nodos);
    }

    /**
     * [DELTA] (2026-11-14) EL REPARTO ES POR LO QUE SE VE, NO POR LO QUE ESTA CERCA.
     *
     * <p>Es la diferencia entre "un anillo alrededor del jugador" y la forma de Voxy: con arena para
     * UN nodo, el que se dibuja es el que ocupa mas pantalla, aunque este lejos, y el de al lado del
     * jugador se queda sin detalle (lo dibuja su padre). Y el control: sin medida, gana el cercano
     * (el comportamiento viejo, que no se rompe). (o_O)</p>
     */
    @Test
    void elRepartoSeGastaEnLoQueOcupaLaPantallaYNoEnLoQueEstaCerca() {
        // Dos raices de nivel 1 con datos, cada una cuesta 40: el tope del nivel 1 es 40, o sea que
        // solo cabe UNA. La de (0,0) esta CERCA y la de (5,0) esta LEJOS.
        // OJO: `medir` las deja en el nivel mas grueso (el nodo mide 2 px) para que el arbol no las
        // subdivida: el test es del ORDEN, no del nivel.
        Fuente medida = new Fuente();
        medida.conDatos(1, 0, 0, 0);
        medida.conDatos(1, 5, 0, 0);
        medida.medir(1, 0, 0, 0, 2.0);
        medida.medir(1, 5, 0, 0, 2.0);
        medida.prioridades.put("1:0:0", 900.0);        // cerca, pero casi no se ve
        medida.prioridades.put("1:5:0", 40_000.0);     // lejos, pero ocupa media pantalla

        ArbolLod.Plan plan = ArbolLod.planificar(medida, FOCAL, 1, new int[]{0, 5}, new int[]{0, 0},
                new long[]{0, 40}, null);

        assertTrue(plan.nodos.contains(LodSeccion.clave(1, 5, 0, 0)),
                "el nodo que ocupa la pantalla tiene que entrar");
        assertFalse(plan.nodos.contains(LodSeccion.clave(1, 0, 0, 0)),
                "el nodo de al lado del jugador no puede comerse la arena si no se ve");

        // CONTROL: sin medida, el orden es por distancia y gana el de (0,0).
        Fuente sinMedida = new Fuente();
        sinMedida.conDatos(1, 0, 0, 0);
        sinMedida.conDatos(1, 5, 0, 0);
        sinMedida.medir(1, 0, 0, 0, 2.0);
        sinMedida.medir(1, 5, 0, 0, 2.0);

        ArbolLod.Plan planCerca = ArbolLod.planificar(sinMedida, FOCAL, 1, new int[]{0, 5},
                new int[]{0, 0}, new long[]{0, 40}, null);

        assertTrue(planCerca.nodos.contains(LodSeccion.clave(1, 0, 0, 0)),
                "sin medida tiene que ganar el mas cercano (el comportamiento de antes)");
    }

    /**
     * [DELTA] (2026-10-31) SIN MEDIDA (la celda estaba fuera del frustum) SE USA LA FORMULA.
     *
     * <p>Una celda que no se ve no se degrada: si se degradara, al girar la camara el nivel saltaria
     * y el terreno haria POP justo en el borde de la vista. Por eso el compute escribe 0 cuando la
     * caja no esta en el frustum y aqui se cae a `focal / distancia`. (o_O)</p>
     */
    @Test
    void sinMedidaSeUsaLaFormulaGeometrica() {
        Fuente f = new Fuente();
        f.conDatos(2, 0, 0, 2);   // datos, pero NINGUNA medida

        ArbolLod.Plan plan = ArbolLod.planificar(f, FOCAL, 2,
                new int[]{0}, new int[]{0}, tope(100_000, 100_000, 100_000), null);

        assertEquals(16, plan.porNivel[0], "sin medida manda la distancia (16 de nivel 0)");
        sinPadreNiHijo(plan.nodos);
    }

    /**
     * [DELTA] (2026-10-31) EL BORDE SE REFINA HASTA EL NIVEL 0 (el corte que vio el General).
     *
     * <p>Una celda cubierta A MEDIAS por los chunks reales no se puede dibujar entera (su parte
     * cubierta se solapa con el terreno real) ni saltar (la parte no cubierta se queda sin nadie que
     * la dibuje: ese era el corte). Se REFINA hasta el nivel 0, donde el solape es de 32 bloques y
     * la geometria sale del mismo almacen que el chunk.</p>
     *
     * <p>Se usa un focal MINUSCULO a proposito: sin la regla de cobertura el arbol no bajaria de
     * nivel (diria "esto es nivel 2 de sobra"). Si el plan baja igual, es la COBERTURA la que manda,
     * no la pantalla. (o_O)</p>
     */
    @Test
    void unaCeldaCubiertaAMediasSeRefinaHastaElNivelCero() {
        Fuente f = new Fuente();
        f.conDatos(2, 0, 0, 2);
        f.parcialArbol(2, 0, 0, 2);

        ArbolLod.Plan plan = ArbolLod.planificar(f, 0.01, 2,
                new int[]{0}, new int[]{0}, tope(100_000, 100_000, 100_000), null);

        assertEquals(16, plan.porNivel[0], "una celda a medias se refina hasta el nivel 0");
        assertEquals(0, plan.porNivel[2], "la raiz NO se dibuja: su parte no cubierta quedaria a medias");
        sinPadreNiHijo(plan.nodos);
    }

    /**
     * [DELTA] (2026-10-31) UNA CELDA TAPADA ENTERA NO SE DIBUJA (nada de doble geometria).
     *
     * <p>Es la otra mitad de la regla: si los chunks cubren el nodo ENTERO, el LOD no pinta nada
     * ahi. Sin esto el LOD se dibujaria debajo del terreno real y el z-buffer decidiria el empate
     * (z-fighting). (o_-)</p>
     */
    @Test
    void unaCeldaTapadaEnteraNoSeDibuja() {
        Fuente f = new Fuente();
        f.conDatos(2, 0, 0, 2);
        f.tapadas.add("2:0:0");

        ArbolLod.Plan plan = ArbolLod.planificar(f, 0.01, 2,
                new int[]{0}, new int[]{0}, tope(100_000, 100_000, 100_000), null);

        assertEquals(0, plan.nodos.size(), "el terreno real la cubre: el LOD no pinta nada");
        assertEquals(0, plan.huecos.size(), "y NO es un hueco: esta tapada");
    }
}
