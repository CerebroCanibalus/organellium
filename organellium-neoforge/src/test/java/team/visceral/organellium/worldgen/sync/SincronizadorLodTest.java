// [DELTA] (2026-10-31) - Module: neoforge
//
// EL CONTRATO DEL ALMACEN CON LA RED: el pedido por red y la celda que llega por la red.
//
// QUE SE FIJA:
//   1. EL PEDIDO POR RED CONSERVA EL NIVEL 0 en el servidor. Sin esto, el servidor tira el nivel 0
//      en cuanto construye el mip y el cliente se queda sin el terreno fino (que es justo lo que
//      el LOD dibuja cerca). Y el control: SIN pedido, el nivel 0 se tira como siempre.
//   2. LA VIA DE RED NO DUPLICA: la celda que llega por la red escribe las MISMAS secciones (las
//      claves son nivel+coordenada), asi que el almacen no crece. Sin esto, el cliente tendria dos
//      copias de cada celda y la memoria se doblaria sin que nada lo dijera.
//
// POR QUE EL PEDIDO VA POR JUGADOR: en un servidor dedicado el `static` del cliente no existe en
// la JVM del servidor, y ademas el servidor tiene varios jugadores, cada uno con su corona. (o_O)
package team.visceral.organellium.worldgen.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.UUID;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.almacen.Almacen;
import team.visceral.organellium.worldgen.almacen.Deposito;
import team.visceral.organellium.worldgen.almacen.PedidoLod;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;

class SincronizadorLodTest {

    /** Celdas propias de este test: el `Deposito` es un singleton y los tests comparten almacen. (x_x) */
    private static final int CELDA_X = 1024;
    private static final int CELDA_Z = 1024;
    /** La otra celda, para el control de "sin pedido". (x_x) */
    private static final int CELDA_X2 = 1088;

    private UUID jugador;

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @AfterEach
    void limpiar() {
        PedidoLod.limpiar();
        if (jugador != null) {
            PedidoLod.limpiarPorJugador(jugador);
            jugador = null;
        }
    }

    /** La celda del kombinat: 64x64x384 bloques con terreno en las 192 capas de abajo. (o_-) */
    private static OrganelliumCoralEscritura.Cuadro celda(int startX, int startZ) {
        OrganelliumCoralEscritura.Paleta paleta = new OrganelliumCoralEscritura.Paleta();
        int piedra = paleta.id(Blocks.STONE.defaultBlockState());

        int bx = 64;
        int by = 384;
        int bz = 64;
        byte[] ids = new byte[bx * by * bz];
        for (int y = 0; y < 192; y++) {
            for (int z = 0; z < bz; z++) {
                for (int x = 0; x < bx; x++) {
                    ids[x + bx * (y + by * z)] = (byte) piedra;
                }
            }
        }
        return new OrganelliumCoralEscritura.Cuadro(startX, -64, startZ, bx, by, bz, paleta, ids);
    }

    private static void esperar(long objetivo) throws InterruptedException {
        long limite = System.nanoTime() + 20_000_000_000L;
        while (Deposito.escritas() < objetivo && System.nanoTime() < limite) {
            Thread.sleep(5L);
        }
    }

    /**
     * EL PEDIDO POR RED CONSERVA EL NIVEL 0.
     *
     * <p>Es lo que hace que el LOD sirva en un servidor dedicado: el servidor tira el nivel 0
     * en cuanto su mip esta (el nivel 0 es un buffer de paso), asi que sin el pedido del cliente la
     * columna fina no existe y el LOD no dibuja el terreno cercano. (o_O)</p>
     */
    @Test
    void elPedidoPorRedConservaElNivel0() throws InterruptedException {
        jugador = UUID.randomUUID();
        int cx = CELDA_X / PedidoLod.BLOQUES_POR_CELDA;
        int cz = CELDA_Z / PedidoLod.BLOQUES_POR_CELDA;

        // El pedido LLEGA POR LA RED: lo publica el manejador del payload.
        PedidoLod.publicarPorJugador(jugador, Set.of(PedidoLod.clave(cx, cz)));

        assertTrue(PedidoLod.pedida(cx, cz), "la celda pedida por un jugador esta pedida");
        assertEquals(1, PedidoLod.jugadores(), "el pedido es por jugador");

        long antes = Deposito.escritas();
        Deposito.publicar(celda(CELDA_X, CELDA_Z));
        esperar(antes + 1);

        Almacen a = Deposito.ver();
        assertNotNull(a, "el almacen debe existir");

        // La seccion de nivel 0 de la franja de abajo (y=-64..-33) tiene que seguir ahi.
        assertNotNull(a.siExiste(0, CELDA_X >> 5, -2, CELDA_Z >> 5),
                "el nivel 0 no se puede tirar si el jugador lo ha pedido por la red");
        assertNotNull(a.siExiste(1, CELDA_X >> 6, -1, CELDA_Z >> 6), "y el mip de nivel 1 existe");
    }

    /**
     * EL CONTROL: sin pedido, el nivel 0 se tira COMO SIEMPRE. Sin este test, el de arriba pasaria
     * aunque el pedido no hiciera nada (o sea, no probaria el mecanismo). (x_x)
     */
    @Test
    void sinPedidoElNivel0SeTiraComoSiempre() throws InterruptedException {
        int cx = CELDA_X2 / PedidoLod.BLOQUES_POR_CELDA;
        int cz = CELDA_Z / PedidoLod.BLOQUES_POR_CELDA;

        assertFalse(PedidoLod.pedida(cx, cz), "nadie ha pedido esta celda");

        long antes = Deposito.escritas();
        Deposito.publicar(celda(CELDA_X2, CELDA_Z));
        esperar(antes + 1);

        Almacen a = Deposito.ver();
        assertNotNull(a);
        assertNull(a.siExiste(0, CELDA_X2 >> 5, -2, CELDA_Z >> 5),
                "sin pedido el nivel 0 se suelta al construir el mip (el comportamiento de siempre)");
        assertNotNull(a.siExiste(1, CELDA_X2 >> 6, -1, CELDA_Z >> 6), "el mip existe igual");
    }

    /**
     * LA VIA DE RED NO DUPLICA LAS SECCIONES: la celda que llega por la red escribe las mismas
     * claves (nivel + coordenada), asi que el almacen no crece. Sin esto el cliente tendria DOS
     * copias de cada celda y la memoria se doblaria sin que nada lo dijera. (o_O)
     */
    @Test
    void laCeldaQueLlegaPorLaRedNoDuplicaLasSecciones() throws InterruptedException {
        int cx = CELDA_X / PedidoLod.BLOQUES_POR_CELDA;
        int cz = CELDA_Z / PedidoLod.BLOQUES_POR_CELDA;
        // El pedido conserva el nivel 0: asi el numero de secciones es estable entre las dos
        // escrituras y la comparacion no miente por el mip que suelta y reconstruye.
        PedidoLod.publicar(Set.of(PedidoLod.clave(cx, cz)));

        long antes = Deposito.escritas();
        Deposito.publicar(celda(CELDA_X, CELDA_Z));
        esperar(antes + 1);

        Almacen a = Deposito.ver();
        assertNotNull(a);
        int seccionesAntes = a.secciones();
        long bytesAntes = a.bytes();
        assertTrue(seccionesAntes > 0, "la celda tiene que estar en el almacen");

        // Y ahora la MISMA celda llega por la red (lo que haria el cliente en un dedicado).
        Deposito.recibir(celda(CELDA_X, CELDA_Z));
        esperar(antes + 2);

        assertEquals(seccionesAntes, a.secciones(),
                "la celda que llega por la red no puede duplicar las secciones");
        assertEquals(bytesAntes, a.bytes(), "ni el contenido");
    }
}
