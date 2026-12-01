// [DELTA] F1a (2026-11-30) - LA PUERTA DEL REGISTRO.
//
// El invariante del plan (`docs/plans/luz-estado-unico.md` 2.2) es UNA linea:
//   sirve(i) == tile >= 0 && (flags & (GRILLA|EMISORES)) == ambos && bakedVersion == version
// y todo lo que F1 promete sale de ahi: si se cumple, no existe "luz de ayer".
//
// Esta puerta fija las cinco cosas que NO dan error de compilacion y SI dan un atlas en negro:
//   1. la clave (coordenadas NEGATIVAS: la mitad del mundo);
//   2. que salir de la caja NO pierda el dato (y reentrar lo encuentre);
//   3. que marcar dos veces sea marcar UNA (el bitmap no tiene capacidad);
//   4. que el contador de sucias no se desincronice (no barre 16.384 en cada frame por el);
//   5. que `sirven()` sea EXACTAMENTE el conteo del invariante.
// (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RegistroSeccionesTest {

    @BeforeEach
    void limpiar() {
        RegistroSecciones.reiniciar();
    }

    /**
     * LA CLAVE: 21 bits con signo por eje. Sin esto, la mitad del mundo (x &lt; 0) cambia de seccion o
     * colisiona con otra, y el sintoma es un parche de luz de otra parte del mapa. (o_-)
     */
    @Test
    void laCoordenadaIdaYVuelta() {
        int[] valores = {0, 1, -1, 7, -7, 123, -123, (1 << 20) - 1, -(1 << 20)};
        for (int x : valores) {
            for (int y : valores) {
                for (int z : valores) {
                    long c = RegistroSecciones.clave(x, y, z);
                    assertEquals(x, RegistroSecciones.sx(c), "x en (" + x + "," + y + "," + z + ")");
                    assertEquals(y, RegistroSecciones.sy(c), "y en (" + x + "," + y + "," + z + ")");
                    assertEquals(z, RegistroSecciones.sz(c), "z en (" + x + "," + y + "," + z + ")");
                }
            }
        }
        // y dos secciones distintas NO pueden compartir clave
        assertNotEquals(RegistroSecciones.clave(0, 0, 0), RegistroSecciones.clave(-1, 0, 0));
        assertNotEquals(RegistroSecciones.clave(-3, 12, 1), RegistroSecciones.clave(-3, 12, 2));
    }

    /** Entrar dos veces es el MISMO registro, y `buscar` lo encuentra (incluida la seccion 0). (o_-) */
    @Test
    void entrarEsIdempotenteYBuscarLaEncuentra() {
        int a = RegistroSecciones.entrar(0, 0, 0);
        int b = RegistroSecciones.entrar(-3, 12, 1);
        assertEquals(a, RegistroSecciones.entrar(0, 0, 0), "la seccion (0,0,0) tiene clave valida");
        assertEquals(b, RegistroSecciones.entrar(-3, 12, 1));
        assertEquals(a, RegistroSecciones.buscar(0, 0, 0));
        assertEquals(b, RegistroSecciones.buscar(-3, 12, 1));
        assertEquals(-1, RegistroSecciones.buscar(4, 4, 4), "una seccion que no entro no existe");
        assertEquals(2, RegistroSecciones.ocupados());
    }

    /**
     * SALIR NO PIERDE EL DATO (plan 2.3-a). Es lo que elimina `caja movida #N` como evento: la seccion
     * que sale solo pierde el SLOT, y al volver ya esta horneada. (o_-)
     */
    @Test
    void salirNoPierdeElDatoYReentrarLoEncuentra() {
        int i = RegistroSecciones.entrar(-3, 12, 1);
        RegistroSecciones.asignarTile(i, 4837);
        RegistroSecciones.conDato(i, RegistroSecciones.F_DATO);
        RegistroSecciones.hornear(i);
        assertTrue(RegistroSecciones.sirve(i), "recien horneado y con dato: sirve");

        RegistroSecciones.salir(i);
        assertFalse(RegistroSecciones.sirve(i), "sin tile no sirve (no se puede leer)");
        assertEquals(-1, RegistroSecciones.tile(i));

        int j = RegistroSecciones.entrar(-3, 12, 1);
        assertEquals(i, j, "reentrar es el MISMO registro, no uno nuevo");
        assertEquals(RegistroSecciones.version(i), RegistroSecciones.horneada(i),
                "la version horneada sobrevive a salir: al volver NO se rehornea");
        assertTrue(RegistroSecciones.puedeSalir(i), "fuera de caja y horneado: se puede desalojar");
    }

    /**
     * MARCAR DOS VECES ES MARCAR UNA (plan 2.3-b). Es la razon por la que el bitmap no puede perder un
     * cambio: no tiene capacidad. Y el contador tiene que cuadrar con el bitmap (si se desincroniza, el
     * horneado no barre y las secciones se quedan negras). (o_-)
     */
    @Test
    void marcarDosVecesEsMarcarUnaYElContadorCuadra() {
        int i = RegistroSecciones.entrar(1, 2, 3);
        RegistroSecciones.cambio(i);
        RegistroSecciones.cambio(i);
        RegistroSecciones.cambio(i);
        assertEquals(3, RegistroSecciones.version(i), "la version SUBE con cada cambio (es monotona)");
        assertTrue(RegistroSecciones.sucia(i));
        assertEquals(1, RegistroSecciones.sucias(), "tres cambios en el mismo registro son UN bit");

        RegistroSecciones.hornear(i);
        assertFalse(RegistroSecciones.sucia(i));
        assertEquals(0, RegistroSecciones.sucias());
        assertEquals(3, RegistroSecciones.horneada(i), "horneada = la version del momento");
    }

    /** Un cambio deja de servir; hornear lo devuelve al invariante. (o_-) */
    @Test
    void unCambioDejaDeServirHastaHornear() {
        int i = RegistroSecciones.entrar(5, 6, 7);
        RegistroSecciones.asignarTile(i, 42);
        RegistroSecciones.conDato(i, RegistroSecciones.F_DATO);
        RegistroSecciones.hornear(i);
        assertTrue(RegistroSecciones.sirve(i));

        RegistroSecciones.cambio(i);
        assertFalse(RegistroSecciones.sirve(i), "con un cambio sin hornear NO sirve (es luz vieja)");
        assertTrue(RegistroSecciones.sucia(i));

        RegistroSecciones.hornear(i);
        assertTrue(RegistroSecciones.sirve(i), "horneado: vuelve a servir");
    }

    /** Sin tile, o sin uno de los dos datos, NO sirve aunque este horneado. (o_-) */
    @Test
    void elInvariantePideTileYLosDosDatos() {
        int i = RegistroSecciones.entrar(0, 0, 1);
        RegistroSecciones.hornear(i);
        assertFalse(RegistroSecciones.sirve(i), "sin tile no sirve");

        RegistroSecciones.asignarTile(i, 1);
        assertFalse(RegistroSecciones.sirve(i), "sin grilla ni emisores no sirve");

        RegistroSecciones.conDato(i, RegistroSecciones.F_GRILLA);
        assertFalse(RegistroSecciones.sirve(i), "con SOLO la grilla no sirve");

        RegistroSecciones.conDato(i, RegistroSecciones.F_EMISORES);
        assertTrue(RegistroSecciones.sirve(i), "tile + las dos + horneado: sirve");
    }

    /**
     * `sirven()` es EXACTAMENTE el conteo del invariante, con estados ALEATORIOS (el caso que no se
     * escribe a mano: tile sin dato, dato sin tile, version adelantada...). Si estos dos numeros
     * discrepan, un consumidor y el contador tienen dos opiniones. (o_-)
     */
    @Test
    void sirvenEsElConteoDelInvariante() {
        Random azar = new Random(20261130L);
        for (int n = 0; n < 300; n++) {
            int i = RegistroSecciones.entrar(azar.nextInt(200) - 100, azar.nextInt(40) - 20, n);
            if (azar.nextBoolean()) {
                RegistroSecciones.asignarTile(i, n);
            }
            if (azar.nextBoolean()) {
                RegistroSecciones.conDato(i, RegistroSecciones.F_GRILLA);
            }
            if (azar.nextBoolean()) {
                RegistroSecciones.conDato(i, RegistroSecciones.F_EMISORES);
            }
            if (azar.nextBoolean()) {
                RegistroSecciones.hornear(i);
            }
            if (azar.nextInt(3) == 0) {
                RegistroSecciones.cambio(i);
            }
        }
        int manual = 0;
        // el conteo manual se hace por las CLAVES de verdad, no por el hueco del pool
        for (int x = -100; x < 100; x++) {
            for (int y = -20; y < 20; y++) {
                for (int z = 0; z < 300; z++) {
                    int i = RegistroSecciones.buscar(x, y, z);
                    if (i >= 0 && RegistroSecciones.tile(i) >= 0
                            && (RegistroSecciones.flags(i) & RegistroSecciones.F_DATO)
                                    == RegistroSecciones.F_DATO
                            && RegistroSecciones.horneada(i) == RegistroSecciones.version(i)) {
                        manual++;
                    }
                }
            }
        }
        assertEquals(manual, RegistroSecciones.sirven(), "sirven() y el conteo del invariante discrepan");
        assertTrue(RegistroSecciones.ocupados() > 0, "el caso no probo nada");
    }

    /** Solo se desaloja lo que esta FUERA de la caja Y horneado. (o_-) */
    @Test
    void desalojarSoloFueraDeCajaYHorneado() {
        int dentro = RegistroSecciones.entrar(0, 0, 0);
        RegistroSecciones.asignarTile(dentro, 1);
        RegistroSecciones.conDato(dentro, RegistroSecciones.F_DATO);
        RegistroSecciones.hornear(dentro);
        assertFalse(RegistroSecciones.puedeSalir(dentro), "esta EN la caja: no se desaloja");

        RegistroSecciones.salir(dentro);
        assertTrue(RegistroSecciones.puedeSalir(dentro), "fuera y horneado: si");

        int sucio = RegistroSecciones.entrar(0, 0, -1);
        RegistroSecciones.salir(sucio);
        RegistroSecciones.cambio(sucio);
        assertFalse(RegistroSecciones.puedeSalir(sucio), "sucio: NO (perderia el cambio)");

        RegistroSecciones.liberar(dentro);
        assertEquals(-1, RegistroSecciones.buscar(0, 0, 0), "liberado: no se encuentra");
    }

    /**
     * EL CURSOR NO PIERDE UN CAMBIO (plan 2.3-c): se marcan 100 registros, se sacan 100 uno a uno y se
     * hornean; el contador tiene que quedar en CERO. Si el cursor se comiera bits (LIFO, reintentos que
     * se agotan), aqui saldria un numero mayor que cero y esa seccion se quedaria negra para siempre.
     * (o_-)
     */
    @Test
    void elCursorNoPierdeUnCambio() {
        int[] registros = new int[100];
        for (int n = 0; n < registros.length; n++) {
            registros[n] = RegistroSecciones.entrar(n, 0, -5);
            RegistroSecciones.asignarTile(registros[n], n);
            RegistroSecciones.conDato(registros[n], RegistroSecciones.F_DATO);
            RegistroSecciones.cambio(registros[n]);
        }
        assertEquals(100, RegistroSecciones.sucias());
        int sacados = 0;
        for (int n = 0; n < 100; n++) {
            int i = RegistroSecciones.siguienteSucia();
            assertTrue(i >= 0, "el cursor perdio un bit (" + n + " de 100)");
            RegistroSecciones.hornear(i);
            sacados++;
        }
        assertEquals(100, sacados);
        assertEquals(0, RegistroSecciones.sucias(), "quedan bits sin sacar: secciones negras");
        assertEquals(-1, RegistroSecciones.siguienteSucia(), "sin sucias el cursor no devuelve nada");
        assertEquals(100, RegistroSecciones.sirven(), "y las 100 sirven");
    }
}
