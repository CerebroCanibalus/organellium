// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DEL ASIGNADOR DE LUMINA DISPERSA (`BrickPool`, paso C1).
//
// POR QUE EXISTE: es aritmetica de estado puro y ahi es donde se esconden los bugs que luego cuestan
// corridas. Una clave perdida es un brick que no se encuentra (la luz desaparece), una clave duplicada
// son dos bricks escribiendose (parpadeo) y una colision mal resuelta deja un slot huerfano (VRAM que
// no vuelve).
//
// LA PUERTA QUE MAS IMPORTA es la del CONTRATO CON LA GPU: la tabla se empaqueta en UNA palabra por
// entrada (20 de etiqueta + 12 de slot) y el vertice la lee con un `texelFetch`. Aqui se simula ese
// vertice sobre el volcado de `volcarA`: si el empaquetado y la busqueda no dicen lo mismo, la GPU
// buscaria bricks donde no estan y seria la clase de fallo que no da error (landmine 111).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrickPoolTest {

    @Test
    void cadaClaveTieneSuSlotYSeEncuentra() {
        BrickPool.reiniciar(64);
        int a = BrickPool.asignar(BrickPool.claveDe(0, 0, 0));
        int b = BrickPool.asignar(BrickPool.claveDe(1, 0, 0));
        int c = BrickPool.asignar(BrickPool.claveDe(0, 7, -3));
        assertTrue(a >= 0 && b >= 0 && c >= 0, "las tres tienen que tener slot");
        assertEquals(a, BrickPool.obtener(BrickPool.claveDe(0, 0, 0)));
        assertEquals(b, BrickPool.obtener(BrickPool.claveDe(1, 0, 0)));
        assertEquals(c, BrickPool.obtener(BrickPool.claveDe(0, 7, -3)));
        assertEquals(BrickPool.NO_HAY, BrickPool.obtener(BrickPool.claveDe(9, 9, 9)),
                "una que no se dio de alta no existe");
    }

    @Test
    void laMismaClaveNoSeDaDeAltaDosVeces() {
        BrickPool.reiniciar(8);
        int a = BrickPool.asignar(BrickPool.claveDe(3, 2, 1));
        assertEquals(BrickPool.NO_HAY, BrickPool.asignar(BrickPool.claveDe(3, 2, 1)),
                "dos slots para la misma clave = dos bricks escribiendose");
        assertEquals(a, BrickPool.obtener(BrickPool.claveDe(3, 2, 1)));
        assertEquals(1, BrickPool.ocupados());
    }

    @Test
    void alLlenarseElRelojDesalojaYElSlotSeReusa() {
        BrickPool.reiniciar(4);
        int[] claves = new int[4];
        for (int i = 0; i < 4; i++) {
            claves[i] = BrickPool.claveDe(i * 17, 0, 0);
            assertTrue(BrickPool.asignar(claves[i]) >= 0, "caben 4");
        }
        assertEquals(4, BrickPool.ocupados());
        for (int s = 0; s < 4; s++) {
            BrickPool.tocar(s);
        }
        int nueva = BrickPool.claveDe(-50, 0, 0);
        assertTrue(BrickPool.asignar(nueva) >= 0, "con el pool lleno, el reloj tiene que hacer sitio");
        assertEquals(1, BrickPool.desalojos(), "un desalojo");
        assertTrue(BrickPool.obtener(nueva) >= 0, "el nuevo se encuentra");
        assertEquals(4, BrickPool.ocupados(), "sigue habiendo 4, no 5");
        int siguen = 0;
        for (int k : claves) {
            if (BrickPool.obtener(k) != BrickPool.NO_HAY) {
                siguen++;
            }
        }
        assertEquals(3, siguen, "el desalojado deja de estar y los otros tres siguen");
    }

    @Test
    void unaColisionSeLlevaLaEntradaAnteriorYLiberaSuSlot() {
        int[] par = dosClavesQueColisionan();
        assertNotNull(par, "tiene que existir un par que colisione (2^19 entradas, 200.000 claves)");
        BrickPool.reiniciar(8);
        int slotA = BrickPool.asignar(par[0]);
        assertTrue(slotA >= 0);
        int slotB = BrickPool.asignar(par[1]);
        assertTrue(slotB >= 0);
        assertEquals(1, BrickPool.colisiones(), "fue una colision");
        assertEquals(BrickPool.NO_HAY, BrickPool.obtener(par[0]), "la primera perdio su entrada");
        assertEquals(slotB, BrickPool.obtener(par[1]));
        assertEquals(1, BrickPool.ocupados(), "y su slot volvio: solo queda uno ocupado");
        // El slot liberado se REUSA (lo hace el propio que llega), asi que lo que se fija es que NO se
        // fuga: dos bricks vivos, ninguno huerfano.
        int otra = BrickPool.claveDe(11, 11, 11);
        int slotC = BrickPool.asignar(otra);
        assertTrue(slotC >= 0, "hay sitio");
        assertEquals(2, BrickPool.ocupados(), "dos bricks vivos, ninguno huerfano");
        assertEquals(slotC, BrickPool.obtener(otra));
    }

    /**
     * [DELTA] (2026-11-15) EL CONTRATO CON LA GPU, SIMULADO.
     *
     * <p>Se vuelca la tabla con `volcarA` y se resuelve la clave como lo hara el vertice: un indice por
     * mezcla, una palabra, y la etiqueta comparada. Si esto no coincide con {@link BrickPool#obtener},
     * el shader buscarа en otro sitio y el brick no aparecera aunque este escrito.</p>
     */
    @Test
    void elVerticeEncuentraLoMismoQueLaCpuSobreElVolcado() {
        BrickPool.reiniciar(16);
        int[] claves = new int[6];
        int[] fichas = new int[6];
        for (int i = 0; i < claves.length; i++) {
            claves[i] = BrickPool.claveDe(i * 29 - 70, i * 3 - 5, 40 - i * 11);
            fichas[i] = BrickPool.asignar(claves[i]);
            assertTrue(fichas[i] >= 0);
        }
        int[] volcado = new int[BrickPool.ENTRADAS];
        BrickPool.volcarA(volcado);
        int mascara = BrickPool.ENTRADAS - 1;
        for (int i = 0; i < claves.length; i++) {
            int entrada = volcado[BrickPool.mezclar(claves[i]) & mascara];
            int etiqueta = BrickPool.etiquetaDeEntrada(entrada);
            assertEquals(BrickPool.etiquetaDe(claves[i]), etiqueta,
                    "la etiqueta del volcado tiene que ser la de la clave");
            assertEquals(fichas[i], BrickPool.slotDeEntrada(entrada),
                    "y el slot del volcado, el que devolvio el alta (simula el texelFetch del vertice)");
        }
        // Y una clave que no esta: su entrada vale ENTRADA_VACIA y la etiqueta NO coincide.
        int fuera = BrickPool.claveDe(-99, 99, -99);
        int entrada = volcado[BrickPool.mezclar(fuera) & mascara];
        assertNotEquals(BrickPool.etiquetaDe(fuera), BrickPool.etiquetaDeEntrada(entrada),
                "una clave ausente no puede colar su etiqueta");
    }

    @Test
    void elEmpaquetadoViveEnLaVentanaYRespetaElSigno() {
        java.util.Set<Integer> vistos = new java.util.HashSet<>();
        for (int x = -20; x <= 20; x += 7) {
            for (int y = -20; y <= 20; y += 7) {
                for (int z = -20; z <= 20; z += 7) {
                    int c = BrickPool.claveDe(x, y, z);
                    assertTrue(c >= 0, "dentro de la ventana");
                    assertTrue(vistos.add(c), "clave repetida para (" + x + "," + y + "," + z + ")");
                }
            }
        }
        assertNotEquals(BrickPool.claveDe(0, 0, 10), BrickPool.claveDe(0, 10, 0),
                "X, Y y Z no se pueden pisar entre si");
        assertNotEquals(BrickPool.claveDe(-1, 0, 0), BrickPool.claveDe(1, 0, 0), "el signo viaja");
        assertEquals(BrickPool.CLAVE_FUERA, BrickPool.claveDe(256, 0, 0), "fuera de la ventana no hay brick");
        assertEquals(BrickPool.CLAVE_FUERA, BrickPool.claveDe(0, -257, 0), "ni por abajo");
    }

    @Test
    void laMezclaRepartePorTodaLaTabla() {
        // Si la mezcla devolviera siempre lo mismo, todas las claves caerian en la misma entrada y la
        // tabla directa seria un ladrillo: un solo brick vivo a la vez.
        java.util.Set<Integer> usado = new java.util.HashSet<>();
        for (int i = 0; i < 4096; i++) {
            usado.add(BrickPool.mezclar(BrickPool.claveDe(i % 256, (i / 16) % 256, -(i % 97))));
        }
        assertTrue(usado.size() > 3900, "la mezcla tiene que repartir (reparte " + usado.size() + "/4096)");
    }

    /**
     * [DELTA] (2026-11-15) LA SUBIDA ES POR CAMBIO, NO POR VOLCADO.
     *
     * <p>Es la respuesta a "¿la subida CPU es segura?": lo que viaja por PCIe son los indices tocados
     * (4 bytes cada uno), no los 2 MB de la tabla ni los bricks (que los escribe el horneado en la GPU).
     * Si esto se rompiera -una entrada que cambia y no se anota- la GPU seguiria leyendo el brick viejo:
     * luz que no se actualiza, sin error.</p>
     */
    @Test
    void soloSeAnotanLasEntradasQueCambian() {
        BrickPool.reiniciar(8);
        int[] idx = new int[16];

        assertEquals(0, BrickPool.sucios(idx), "sin altas no hay nada que subir");

        int a = BrickPool.claveDe(1, 2, 3);
        int b = BrickPool.claveDe(-4, 5, -6);
        BrickPool.asignar(a);
        BrickPool.asignar(b);
        int n = BrickPool.sucios(idx);
        assertEquals(2, n, "dos altas = dos entradas (no la tabla entera)");
        assertEquals(BrickPool.mezclar(a) & (BrickPool.ENTRADAS - 1), idx[0], "la primera, la de `a`");
        assertEquals(BrickPool.mezclar(b) & (BrickPool.ENTRADAS - 1), idx[1]);

        BrickPool.limpiarSucios();
        assertEquals(0, BrickPool.sucios(idx), "tras limpiar no queda nada pendiente");

        // Un desalojo tambien escribe: la entrada del desalojado se borra.
        BrickPool.reiniciar(1);
        int c = BrickPool.claveDe(7, 7, 7);
        int d = BrickPool.claveDe(-7, -7, -7);
        BrickPool.asignar(c);
        BrickPool.limpiarSucios();
        BrickPool.tocar(0);
        BrickPool.asignar(d);
        assertTrue(BrickPool.sucios(idx) >= 1, "el desalojo deja su entrada sucia");
        assertEquals(1, BrickPool.desalojos());
        assertEquals(BrickPool.NO_HAY, BrickPool.obtener(c), "y la vieja ya no se encuentra");
    }
    /**
     * [DELTA] (2026-11-15) UN POOL QUE NO HA NACIDO NO ASIGNA, Y ESO ES UN FALLO MUDO.
     *
     * <p>Destapado por la primera corrida con la tabla encendida: el log decia {@code pool=0 bricks}
     * porque nadie habia llamado a {@code reiniciar}. Con capacidad 0, {@code asignar} devuelve
     * {@code NO_HAY} y no avisa: la tabla existiria, el vertice preguntaria, y no habria ni un brick -
     * sin un solo error. {@code asegurar()} cierra esa puerta.</p>
     */
    @Test
    void unPoolSinNacerNoAsignaYasegurarLoArregla() {
        // Estado recien cargado de la clase (o tras un fallo previo): capacidad 0 => nada se asigna.
        BrickPool.reiniciar(0);
        assertEquals(0, BrickPool.capacidad(), "con 0 no hay capacidad");
        assertEquals(BrickPool.NO_HAY, BrickPool.asignar(BrickPool.claveDe(1, 1, 1)),
                "un pool sin capacidad no asigna (y NO lanza: por eso hace falta asegurar)");

        BrickPool.asegurar();
        assertEquals(BrickPool.MAX_SLOTS, BrickPool.capacidad(), "asegurar da la capacidad completa");
        assertTrue(BrickPool.asignar(BrickPool.claveDe(1, 1, 1)) >= 0, "y ahora si asigna");
    }

    /**
     * [DELTA] (2026-11-15) UNA SECCION SON 8 BRICKS (16 bloques = 2x2x2 de 8), y la segunda vez no da
     * de alta nada.
     *
     * <p>La idempotencia no es cosmetica: `altaSeccion` se llama desde `pushDirty`, que corre en cada
     * evento de bloque y en cada halo (hasta 27 secciones). Si volviera a dar de alta lo que ya esta,
     * cada llamada encolaria 8 entradas sucias, la lista (256) se desbordaria en un frame y el que sube
     * haria un volcado completo de 2 MB **por frame**: justo el coste que el §4-ter descarta.</p>
     */
    @Test
    void altaSeccionDaOchoBricksYLaSegundaVezNada() {
        BrickPool.reiniciar(64);
        int[] idx = new int[64];

        assertEquals(8, BrickPool.altaSeccion(3, 2, -5), "16 bloques = 2x2x2 bricks");
        assertEquals(8, BrickPool.ocupados());
        assertEquals(8, BrickPool.sucios(idx), "y las 8 entradas van a la lista de sucias");

        BrickPool.limpiarSucios();
        assertEquals(0, BrickPool.altaSeccion(3, 2, -5), "la misma seccion no da de alta nada nuevo");
        assertEquals(0, BrickPool.sucios(idx), "y NO ensucia: el regimen no puede desbordar la lista");
        assertEquals(8, BrickPool.ocupados(), "ni se duplica");
    }

    /** [DELTA] (2026-11-15) Fuera de la ventana no hay brick, y se CUENTA (si no, seria un fallo mudo). */
    @Test
    void fueraDeLaVentanaNoHayBrickYSeCuenta() {
        BrickPool.reiniciar(64);
        assertEquals(0, BrickPool.altaSeccion(200, 0, 0), "la seccion 200 esta a 3200 bloques");
        assertTrue(BrickPool.fueraDeVentana() > 0, "las claves de fuera se cuentan");
        assertEquals(0, BrickPool.ocupados());

        int antes = (int) BrickPool.fueraDeVentana();
        assertEquals(8, BrickPool.altaSeccion(2, 2, 2), "esta si esta dentro (+-2048 bloques)");
        assertEquals(antes, (int) BrickPool.fueraDeVentana(), "y no suma descartes");
    }

    /** Busca dos claves distintas que caigan en la MISMA entrada de la tabla. (o_-) */
    private static int[] dosClavesQueColisionan() {
        java.util.Map<Integer, Integer> vistas = new java.util.HashMap<>();
        for (int i = 0; i < 200_000; i++) {
            int clave = BrickPool.claveDe((i % 512) - 256, ((i / 512) % 512) - 256,
                    ((i / 262_144) % 512) - 256);
            if (clave < 0) {
                continue;
            }
            int entrada = BrickPool.mezclar(clave) & (BrickPool.ENTRADAS - 1);
            Integer previa = vistas.put(entrada, clave);
            if (previa != null && previa != clave
                    && BrickPool.etiquetaDe(previa) != BrickPool.etiquetaDe(clave)) {
                return new int[]{previa, clave};
            }
        }
        return null;
    }
}
