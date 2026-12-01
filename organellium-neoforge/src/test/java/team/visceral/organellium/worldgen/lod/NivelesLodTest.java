// [DELTA] (2026-10-31) - Module: neoforge
//
// EL GATE DE LA GEOMETRIA DE LOS NIVELES Y DEL REPARTO DE LA ARENA.
//
// POR QUE EXISTE: el numero de niveles estaba escrito a mano en tres sitios (`Math.min(2, nivel)`,
// `new int[3]` y un `REPARTO` de tres porcentajes). Subir a los niveles 3 y 4 es anadir dos
// entradas a una tabla, y si la tabla y las tablas por nivel se desincronizan el sintoma es
// SILENCIOSO: el nivel 3 se cobra contra el presupuesto del 2 y el LOD dibuja de menos sin un solo
// error. Estos tests fijan la aritmetica para que eso no pueda pasar sin ponerse rojo.
//
// LAS REGLAS QUE FIJA:
//  1. El lado del nodo y los chunks por lado crecen con el nivel y NO desbordan (nivel 0 incluido).
//  2. El coste tipico es monotono (un nivel mas grueso nunca cuesta mas) y la serie converge.
//  3. El reparto cubre TODOS los niveles, suma EXACTAMENTE el presupuesto y le da algo a cada uno.
//  4. El anillo (el nivel grueso) se paga con su parte y el radio crece con el presupuesto.
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.render.lod.ArbolLod;

class NivelesLodTest {

    /** [DELTA] (2026-10-31) El lado del nodo, nivel a nivel: 32, 64, 128, 256, 512. (o_-) */
    @Test
    void elLadoDelNodoDoblaEnCadaNivel() {
        int[] esperado = {32, 64, 128, 256, 512};

        for (int n = 0; n <= NivelesLod.MAX; n++) {
            assertEquals(esperado[n], NivelesLod.ladoBloques(n), "lado del nivel " + n);
            assertEquals(esperado[n] / 16, NivelesLod.ladoChunks(n), "chunks del nivel " + n);
            assertEquals(1 << n, NivelesLod.bloquesPorVoxel(n), "bloques por voxel del nivel " + n);
        }
    }

    /**
     * [DELTA] (2026-10-31) NIVEL 0 Y NIVELES FUERA DE RANGO: el lado NUNCA es 0.
     *
     * <p>Es la landmine 52: con `4 << (nivel - 1)` el nivel 0 da un desplazamiento NEGATIVO (Java lo
     * evalua modulo 32) y el lado sale 0, con lo que TODA seccion "cabe dentro del circulo de
     * chunks" y el LOD no dibuja nada. Un nivel de mas (5, 99) tiene que acotarse, no reventar.
     * (x_x)</p>
     */
    @Test
    void elNivelCeroYLosNivelesDeMasNoDanLadoCero() {
        assertTrue(NivelesLod.ladoBloques(0) > 0, "el nivel 0 tiene lado");
        assertEquals(NivelesLod.ladoBloques(NivelesLod.MAX), NivelesLod.ladoBloques(99),
                "un nivel de mas se acota al maximo");
        assertEquals(NivelesLod.ladoBloques(0), NivelesLod.ladoBloques(-3),
                "un nivel negativo se acota al 0");
    }

    /**
     * [DELTA] (2026-10-31) EL COSTE TIPICO ES MONOTONO Y CONVERGE.
     *
     * <p>Medido: 14.700 / 7.700 / 5.000. Extrapolado: los niveles 3 y 4 siguen bajando pero NO
     * llegan a cero (la serie converge a una meseta), porque las caras verticales y la variacion de
     * luz rompen la fusion del greedy. Si algun dia la tabla se mide, estos numeros cambian y el
     * test sigue valiendo: lo que fija es la FORMA, no los valores. (o_-)</p>
     */
    @Test
    void elCosteBajaConElNivelYNoLlegaACero() {
        int anterior = Integer.MAX_VALUE;

        for (int n = 0; n <= NivelesLod.MAX; n++) {
            int coste = NivelesLod.costeTipico(n);

            assertTrue(coste > 0, "el nivel " + n + " cuesta 0");
            assertTrue(coste < anterior, "el nivel " + n + " no es mas barato que el anterior");
            anterior = coste;
        }

        assertEquals(14_700, NivelesLod.costeTipico(0), "el nivel 0 es el medido");
        assertTrue(NivelesLod.costeTipico(NivelesLod.MAX) > 1_000,
                "el nivel mas grueso sigue costando (la serie converge, no cae a cero)");
    }

    /**
     * [DELTA] (2026-10-31) EL REPARTO CUBRE TODOS LOS NIVELES Y SUMA EL PRESUPUESTO AL VERTICE.
     *
     * <p>Con division entera, cuatro niveles pierden hasta 3 vertices por corte y el nivel 0 (el que
     * se mira) es el que se queda sin ellos. Y un nivel sin casilla se cobraria contra la del
     * ultimo, que es el fallo silencioso que este test caza. (x_x)</p>
     */
    @Test
    void elRepartoDaUnaCasillaPorNivelYSumaElPresupuesto() {
        long presupuesto = 699_050;   // la arena del LOD medida (16 MB de vertices)

        for (int max = 0; max <= NivelesLod.MAX; max++) {
            long[] tope = NivelesLod.repartir(presupuesto, max);

            assertEquals(max + 1, tope.length, "casillas para nivelMax=" + max);

            long suma = 0;

            for (int n = 0; n <= max; n++) {
                assertTrue(tope[n] > 0, "el nivel " + n + " se queda sin arena (max=" + max + ")");
                suma += tope[n];
            }

            assertEquals(presupuesto, suma, "el reparto no suma el presupuesto (max=" + max + ")");
        }
    }

    /**
     * [DELTA] (2026-10-31) EL ANILLO SE PAGA CON LA PARTE DEL NIVEL GRUESO.
     *
     * <p>Medido 31-10: con el presupuesto total, el anillo se comia el 96 % y a los finos les
     * quedaban menos vertices que una columna (`n0Plan=0`: CERO columnas de nivel 0). La regla es
     * que el nivel grueso cobra SU anillo y nada mas. (x_x)</p>
     */
    @Test
    void elNivelGruesoNoSeComeLaArenaDeLosFinos() {
        long presupuesto = 699_050;
        long[] tope = NivelesLod.repartir(presupuesto, 4);

        int costeGrueso = NivelesLod.costeTipico(4);
        long columnasQuePaga = tope[4] / costeGrueso;

        // El anillo es un cuadrado (2r+1)^2: lo que se lleva es EXACTAMENTE ese cuadrado.
        assertTrue(columnasQuePaga >= 9, "el anillo no llega ni a 3x3: " + columnasQuePaga);
        assertTrue(columnasQuePaga <= 121, "el nivel grueso se lleva medio anillo: " + columnasQuePaga);
        assertTrue(tope[0] > tope[4], "el nivel fino (el que se mira) tiene menos arena que el anillo");
    }

    /** [DELTA] (2026-10-31) Mas presupuesto = radio igual o mayor (y nunca 0). (o_-) */
    @Test
    void elRadioDelAnilloCreceConElPresupuesto() {
        int anterior = 0;

        for (long tope = 1_000; tope <= 10_000_000; tope *= 4) {
            int radio = NivelesLod.radioQuePaga(tope, 4);

            assertTrue(radio >= 1, "radio 0 con tope " + tope);
            assertTrue(radio >= anterior, "el radio bajo al subir el presupuesto");
            anterior = radio;
        }
    }

    /**
     * [DELTA] (2026-10-31) EL ARBOL FUNCIONA CON CINCO NIVELES, no solo con tres.
     *
     * <p>Es el test que caza el `new int[3]`: con cinco niveles, `porNivel` tiene que tener cinco
     * casillas y el gasto del nivel 3 no puede caer en la del 2. (o_O)</p>
     */
    @Test
    void elArbolLlegaAlNivelCuatro() {
        ArbolLod.Consulta consulta = new ArbolLod.Consulta() {
            @Override
            public boolean hayDatos(int nivel, int sx, int sz) {
                return true;   // el arbol entero tiene datos
            }

            @Override
            public boolean tapada(int nivel, int sx, int sz) {
                return false;
            }

            @Override
            public double distancia(int nivel, int sx, int sz) {
                return Math.hypot((sx + 0.5) * NivelesLod.ladoBloques(nivel),
                        (sz + 0.5) * NivelesLod.ladoBloques(nivel));
            }

            @Override
            public int coste(int nivel, int sx, int sz) {
                return NivelesLod.costeTipico(nivel);
            }
        };

        long[] tope = new long[NivelesLod.MAX + 1];

        for (int n = 0; n <= NivelesLod.MAX; n++) {
            tope[n] = 10_000_000L;
        }

        ArbolLod.Plan plan = ArbolLod.planificar(consulta, 453.0, NivelesLod.MAX,
                new int[]{0}, new int[]{0}, tope, null);

        assertEquals(NivelesLod.MAX + 1, plan.porNivel.length, "una casilla por nivel");
        assertEquals(NivelesLod.MAX + 1, plan.gastado.length, "una casilla de gasto por nivel");

        int suma = 0;

        for (int casilla : plan.porNivel) {
            suma += casilla;
        }

        assertEquals(plan.nodos.size(), suma, "la sonda por nivel no cuenta todos los nodos");
        assertTrue(plan.porNivel[0] > 0, "no se dibujo NI UNA columna de nivel 0");
        assertEquals(0, plan.huecos.size(), "con datos y presupuesto de sobra no hay huecos");
    }

    /**
     * [DELTA] (2026-10-31) UN TOPE CORTO REVIENTA CON NOMBRE, no cobra al nivel equivocado.
     *
     * <p>Si `tope` tiene tres casillas y el arbol dibuja cinco niveles, el gasto del nivel 3 se le
     * cobraria al 2 en silencio: el plan saldria recortado y nadie sabria por que. (x_x)</p>
     */
    @Test
    void unTopeCortoRevientaEnVezDeCobrarAlNivelEquivocado() {
        ArbolLod.Consulta consulta = new ArbolLod.Consulta() {
            @Override
            public boolean hayDatos(int nivel, int sx, int sz) {
                return true;
            }

            @Override
            public boolean tapada(int nivel, int sx, int sz) {
                return false;
            }

            @Override
            public double distancia(int nivel, int sx, int sz) {
                return 100.0;
            }

            @Override
            public int coste(int nivel, int sx, int sz) {
                return 10;
            }
        };

        assertThrows(IllegalArgumentException.class, () -> ArbolLod.planificar(
                consulta, 453.0, 4, new int[]{0}, new int[]{0}, new long[]{100, 100, 100}, null));
    }

    /** [DELTA] (2026-10-31) El tope de niveles que declara el arbol es el de la clase comun. (o_-) */
    @Test
    void elArbolYLaGeometriaCompartenElMismoTope() {
        assertArrayEquals(new int[]{NivelesLod.ladoBloques(0), NivelesLod.ladoBloques(4)},
                new int[]{ArbolLod.ladoBloques(0), ArbolLod.ladoBloques(4)});
        assertEquals(NivelesLod.LADO_NIVEL_0, ArbolLod.LADO_NIVEL_0);
    }

    /**
     * [DELTA] (2026-11-14) EL ALCANCE FIJO: el anillo se paga con SU coste, no con la cuota del 30 %.
     *
     * <p>Es la pieza que convierte el alcance en una decision de producto (la vista, la niebla) en
     * vez de una consecuencia de la arena. El test fija las dos mitades: (a) con un radio que cabe,
     * el reparto le da EXACTAMENTE el coste de ese anillo, (b) con un radio que no cabe, el radio
     * BAJA (un alcance impagable degrada a menos distancia, nunca a un borde sin geometria). (o_O)</p>
     */
    @Test
    void elAlcanceFijoPagaSuPropioAnilloYSeEncogeSiNoCabe() {
        long presupuesto = 10_000_000L;
        int nivel = 2;
        int radio = 3;
        long costeAnillo = (2L * radio + 1L) * (2L * radio + 1L) * NivelesLod.costeTipico(nivel);

        assertEquals(radio, NivelesLod.radioAnillo(presupuesto, nivel, radio), "el radio pedido cabe");

        long[] tope = NivelesLod.repartir(presupuesto, nivel, radio);

        assertEquals(costeAnillo, tope[nivel],
                "el nivel grueso tiene que recibir el coste del anillo pedido, ni mas ni menos");
        assertEquals(presupuesto, tope[0] + tope[1] + tope[2], "el reparto sigue sumando el total");

        // (b) Un alcance absurdo (radio 400 = 801x801 columnas) no cabe: el radio baja.
        int pedido = 400;
        int real = NivelesLod.radioAnillo(presupuesto, nivel, pedido);

        assertTrue(real < pedido, "un alcance que no cabe tiene que encogerse");
        assertTrue(real >= 1, "pero nunca a cero");

        long[] apretado = NivelesLod.repartir(presupuesto, nivel, pedido);

        assertTrue(apretado[nivel] < presupuesto,
                "el anillo no puede comerse la arena entera (los finos existen)");
        assertTrue(apretado[0] > 0, "y el nivel 0 tiene que conservar su parte");
    }
}
