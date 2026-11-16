// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DEL NUCLEO DE LUMINA DISPERSA (`BrickPool`, cache directa).
//
// POR QUE EXISTE: es aritmetica de estado puro y ahi es donde se esconden los bugs que luego cuestan
// corridas. Un slot mal calculado es un brick que no se encuentra (la luz desaparece), un slot compartido
// por dos claves son dos bricks escribiendose (parpadeo), y una etiqueta que devuelve el valor RESERVADO
// hace que el vertice crea tener brick donde hay basura (luz de otro sitio).
//
// DESDE EL 2026-11-15 NO HAY RELOJ NI TABLA: el slot es `hash(clave) & 4095`. Asi que lo que mas importa
// aqui es (a) que la ida sea determinista, (b) que una colision se comporte (el que llega despues gana y
// el anterior deja de encontrarse) y (c) que la etiqueta NUNCA sea la reservada.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrickPoolTest {

    @Test
    void cadaClaveTieneSuSlotYSeEncuentra() {
        BrickPool.reiniciar(64);
        int a = BrickPool.asignar(BrickPool.claveDe(0, 0, 0));
        int b = BrickPool.asignar(BrickPool.claveDe(1, 0, 0));
        int c = BrickPool.asignar(BrickPool.claveDe(0, 7, -3));
        assertTrue(a >= 0 && b >= 0 && c >= 0, "las tres tienen que tener slot");
        assertEquals(BrickPool.slotDe(BrickPool.claveDe(0, 0, 0)), a, "el slot es una funcion de la clave");
        assertEquals(a, BrickPool.obtener(BrickPool.claveDe(0, 0, 0)));
        assertEquals(c, BrickPool.obtener(BrickPool.claveDe(0, 7, -3)));
        assertEquals(BrickPool.NO_HAY, BrickPool.obtener(BrickPool.claveDe(9, 9, 9)),
                "una que no se dio de alta no existe");
    }

    @Test
    void laMismaClaveNoSeDaDeAltaDosVeces() {
        BrickPool.reiniciar(8);
        int a = BrickPool.asignar(BrickPool.claveDe(3, 2, 1));
        assertEquals(BrickPool.NO_HAY, BrickPool.asignar(BrickPool.claveDe(3, 2, 1)),
                "dos altas para la misma clave = dos bricks escribiendose");
        assertEquals(a, BrickPool.obtener(BrickPool.claveDe(3, 2, 1)));
        assertEquals(1, BrickPool.ocupados());
    }

    /**
     * [DELTA] (2026-11-15) LA COLISION: el que llega despues se queda el slot y el anterior desaparece.
     *
     * <p>Es el precio de no tener tabla, y tiene que ser BENIGNO: el vertice de la clave pisada no
     * encontrara etiqueta y caera al compósito. Lo que NO puede pasar es que las dos claves se encuentren
     * (dos bricks escribiendose) ni que la pisada siga ganando.</p>
     */
    @Test
    void unaColisionSeQuedaConElSlotYUaNoSeEncuentraElAnterior() {
        int[] par = dosClavesQueColisionan();
        BrickPool.reiniciar(16);
        int slotA = BrickPool.asignar(par[0]);
        assertTrue(slotA >= 0);
        int slotB = BrickPool.asignar(par[1]);
        assertEquals(slotA, slotB, "las dos claves caen en el MISMO slot (es la definicion de colision)");
        assertEquals(1, BrickPool.colisiones());
        assertEquals(BrickPool.NO_HAY, BrickPool.obtener(par[0]), "la primera ya no se encuentra");
        assertEquals(slotB, BrickPool.obtener(par[1]), "y la segunda si");
        assertEquals(1, BrickPool.ocupados(), "un slot, no dos");
    }

    /**
     * [DELTA] (2026-11-15) **LA ETIQUETA NUNCA ES `TAG_INVALIDO`**.
     *
     * <p>Es el valor reservado para que un atlas sin escribir (o el blanco del vendor) no case nunca. Si
     * `etiquetaDe` pudiera devolverlo, una clave de verdad leeria el tag de un texel virgen y el vertice
     * aceptaria el brick: luz de otro sitio, sin error y una vez por frame.</p>
     */
    @Test
    void laEtiquetaNuncaEsLaReservada() {
        int reservadas = 0;
        for (int i = 0; i < 300_000; i++) {
            int clave = BrickPool.claveDe((i % 512) - 256, ((i / 512) % 512) - 256, 5);
            if (clave < 0) {
                continue;
            }
            int tag = BrickPool.etiquetaDe(clave);
            assertTrue(tag >= 0 && tag <= BrickPool.MASCARA_ETIQUETA, "la etiqueta cabe en 20 bits");
            if (tag == BrickPool.TAG_INVALIDO) {
                reservadas++;
            }
        }
        assertEquals(0, reservadas, "ninguna clave puede producir el valor reservado");
    }

    /**
     * [DELTA] (2026-11-15) El hash reparte por todo el pool... con la cuenta de la paradoja del cumpleanos.
     *
     * <p><b>OJO AL NUMERO</b>: 4000 claves en 4096 slots NO ocupan 4000 slots, ocupan
     * `4096 * (1 - e^(-4000/4096))` = ~2550. Pedir 3800 era matematicamente imposible y el gate fallaba
     * por mi cuenta, no por el codigo. Lo que se fija aqui es que el reparto NO sea degenerado (un hash
     * roto daria un punado de slots), y el numero medido de colisiones es el que dice si 4096 bricks
     * bastan: con las 2048 de la caja, ~1/4 caen en un slot ya ocupado y el vertice cae al compósito.</p>
     */
    @Test
    void elHashRepartePorTodoElPool() {
        java.util.Set<Integer> usados = new java.util.HashSet<>();
        for (int i = 0; i < 4000; i++) {
            int clave = BrickPool.claveDe(i % 20, (i / 20) % 20, i / 400);
            usados.add(BrickPool.slotDe(clave));
        }
        assertTrue(usados.size() > 2000,
                "4000 claves tienen que repartirse por miles de slots (reparte " + usados.size() + ")");
    }

    @Test
    void unPoolSinNacerNoAsignaYasegurarLoArregla() {
        BrickPool.reiniciar(0);
        assertEquals(0, BrickPool.capacidad());
        assertEquals(BrickPool.NO_HAY, BrickPool.asignar(BrickPool.claveDe(1, 1, 1)),
                "un pool sin capacidad no asigna (y NO lanza: por eso hace falta asegurar)");
        BrickPool.asegurar();
        assertEquals(BrickPool.MAX_SLOTS, BrickPool.capacidad(), "asegurar da la capacidad completa");
        assertTrue(BrickPool.asignar(BrickPool.claveDe(1, 1, 1)) >= 0);
    }

    @Test
    void altaSeccionDaOchoBricksYLaSegundaVezNada() {
        BrickPool.reiniciar(64);
        assertEquals(8, BrickPool.altaSeccion(3, 2, -5), "16 bloques = 2x2x2 bricks");
        assertEquals(8, BrickPool.ocupados());
        assertEquals(0, BrickPool.altaSeccion(3, 2, -5), "la misma seccion no da de alta nada nuevo");
        assertEquals(8, BrickPool.ocupados());
        // Y en un mundo lejos del origen tambien (el bug de la partida del 16-11: aqui salia 0).
        assertEquals(8, BrickPool.altaSeccion(400, 60, -500), "una seccion a 6400 bloques tambien tiene bricks");
    }


    /**
     * [DELTA] (2026-11-16) **LA CLAVE DA LA VUELTA**: ya no hay ventana que rechace.
     *
     * <p>Con ventana (+-2048 bloques) la feature arranco INERTE en la partida del General: todas las
     * claves salian fuera. Ahora la clave se reparte por sus 9 bits por eje y dos bricks a 4096 bloques
     * exactos la comparten (aliasing benigno: la caja mide 128 bloques y no pueden estar dentro a la vez).</p>
     */
    @Test
    void laClaveDaLaVueltaYNoRechazaNada() {
        java.util.Set<Integer> vistos = new java.util.HashSet<>();
        for (int x = -20; x <= 20; x += 7) {
            for (int y = -20; y <= 20; y += 7) {
                for (int z = -20; z <= 20; z += 7) {
                    int c = BrickPool.claveDe(x, y, z);
                    assertTrue(c >= 0, "siempre hay clave");
                    assertTrue(vistos.add(c), "clave repetida para (" + x + "," + y + "," + z + ")");
                }
            }
        }
        assertNotEquals(BrickPool.claveDe(0, 0, 10), BrickPool.claveDe(0, 10, 0),
                "X, Y y Z no se pueden pisar entre si");
        assertNotEquals(BrickPool.claveDe(-1, 0, 0), BrickPool.claveDe(1, 0, 0), "el signo viaja");

        // Lejos del origen TAMBIEN hay clave (esto era el bug: antes devolvia CLAVE_FUERA).
        assertTrue(BrickPool.claveDe(5000, 70, -9000) >= 0, "un mundo lejos del origen tambien tiene bricks");
        assertTrue(BrickPool.claveDe(200, 0, 0) >= 0);

        // Y el aliasing esta DECLARADO: 512 bricks = 4096 bloques => la misma clave.
        assertEquals(BrickPool.claveDe(0, 0, 0), BrickPool.claveDe(512, 0, 0),
                "512 bricks son 4096 bloques: la clave da la vuelta (aliasing benigno)");
    }

    /** Busca dos claves distintas que caigan en el MISMO slot. (o_-) */
    private static int[] dosClavesQueColisionan() {
        java.util.Map<Integer, Integer> vistas = new java.util.HashMap<>();
        for (int i = 0; i < 200_000; i++) {
            int clave = BrickPool.claveDe((i % 512) - 256, ((i / 512) % 512) - 256,
                    ((i / 262_144) % 512) - 256);
            if (clave < 0) {
                continue;
            }
            Integer previa = vistas.put(BrickPool.slotDe(clave), clave);
            if (previa != null && previa != clave) {
                return new int[]{previa, clave};
            }
        }
        throw new AssertionError("con 4096 slots y 200.000 claves tiene que haber una colision");
    }
}
