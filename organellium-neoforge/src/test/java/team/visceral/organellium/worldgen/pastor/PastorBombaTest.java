// [DELTA] (2026-10-28) ADR-0021 v2: puertas del motor de la BOMBA.
//
// Que se prueba y por que (no son tests de adorno):
//  1. PARALELISMO REAL del drenaje: 4 unidades que se esperan en una barrera. Si el motor fuera
//     serial (que es exactamente el defecto que ataca), la barrera jamas se rompe y el test FALLA.
//     Es la unica forma de afirmar "corren a la vez" sin creerselo.
//  2. RE-ENCOLADO: si el cuerpo devuelve un future pendiente, la unidad vuelve a la cola al
//     completarse; con `thenRun` (el bug pagado el 20/10) no volveria si completara con excepcion.
//  3. CLAIMS: dos FEATURES a Chebyshev <= 2 comparten escritura => el segundo espera; a distancia
//     3 no solapan => entra en el acto. Y las celdas son (2r+1)^2. (o_o)
package team.visceral.organellium.worldgen.pastor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;

class PastorBombaTest {

    private static ChunkStatus FEATURES;
    private static ChunkStatus CARVERS;
    private static ChunkStatus NOISE;
    private static ChunkStatus LIGHT;

    @BeforeAll
    static void arranqueVanilla() {
        // ChunkStatus registra sus estados en BuiltInRegistries: exige bootstrap previo. (x_x)
        TestBootstrap.vanilla();
        FEATURES = ChunkStatus.FEATURES;
        CARVERS = ChunkStatus.CARVERS;
        NOISE = ChunkStatus.NOISE;
        LIGHT = ChunkStatus.LIGHT;
    }

    /** Espera activa con tope (sin sleeps ciegos de duracion arbitraria). (o_-) */
    private static boolean esperar(java.util.function.BooleanSupplier cond, long ms) throws InterruptedException {
        long limite = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < limite) {
            if (cond.getAsBoolean()) {
                return true;
            }
            Thread.sleep(2L);
        }
        return cond.getAsBoolean();
    }

    @Test
    void elDrenajeCorreVariasUnidadesALaVez() throws Exception {
        int n = 4;
        CyclicBarrier barrera = new CyclicBarrier(n);
        AtomicInteger juntos = new AtomicInteger();

        // OJO: devolver un future YA COMPLETADO significa "reanuda en el acto" (contrato de
        // `runUntilWait`), no "termine": el motor volveria a encolarla y giraria en caliente.
        // Terminada = null. (x_x)
        PastorBomba.Drenaje<Integer> d = new PastorBomba.Drenaje<>(n, "t-bomba-par", u -> {
            try {
                barrera.await(3L, TimeUnit.SECONDS);
            } catch (Exception e) {
                return null; // timeout: NO se conto como junto
            }
            juntos.incrementAndGet();
            return null;
        });
        d.arrancar();
        try {
            d.admitir(List.of(1, 2, 3, 4));
            assertTrue(esperar(() -> juntos.get() == n, 6_000L),
                    "la barrera de " + n + " solo se rompe si las 4 unidades corren a la vez");
            assertEquals(n, d.maxParalelo(), "la sonda tiene que ver 4 en paralelo");
        } finally {
            d.parar();
        }
    }

    @Test
    void unaUnidadConFuturePendienteVuelveAlaCola() throws Exception {
        AtomicInteger llamadas = new AtomicInteger();
        CompletableFuture<Object> pendiente = new CompletableFuture<>();

        PastorBomba.Drenaje<String> d = new PastorBomba.Drenaje<>(1, "t-bomba-re", u -> {
            if (llamadas.incrementAndGet() == 1) {
                return pendiente; // parkada: tiene que volver al completarse
            }
            return null; // segundo pase: terminada
        });
        d.arrancar();
        try {
            d.admitir("x");
            assertTrue(esperar(() -> llamadas.get() == 1, 3_000L), "arranco y se parkó");
            pendiente.complete(null);
            assertTrue(esperar(() -> llamadas.get() == 2, 3_000L), "el future completo la devuelve a la cola");
            assertEquals(2, llamadas.get(), "exactamente dos pases: ni se pierde ni se duplica");
        } finally {
            d.parar();
        }
    }

    @Test
    void losClaimsDeEscrituraSeExcluyenCuandoSolapan() throws Exception {
        PastorBomba.Celdas c = new PastorBomba.Celdas();
        long[] centro0 = PastorBomba.celdasDe(new ChunkPos(0, 0), 1);
        long[] centro1 = PastorBomba.celdasDe(new ChunkPos(1, 0), 1);

        assertEquals(9, centro0.length, "(2r+1)^2 con r=1 = 9 celdas");

        c.bloquear(centro0);
        AtomicBoolean entro = new AtomicBoolean();
        Thread t = new Thread(() -> {
            c.bloquear(centro1); // solapa con centro0 (FEATURES vecinos)
            entro.set(true);
            c.soltar();
        }, "t-bomba-claim");
        t.setDaemon(true);
        t.start();

        Thread.sleep(150L);
        assertFalse(entro.get(), "dos regiones de escritura solapadas no pueden entrar a la vez");
        assertEquals(9, c.tam(), "mientras espera, las celdas son solo las del primero");

        c.soltar(); // el primero libera: el segundo tiene que entrar
        t.join(3_000L);
        assertTrue(entro.get(), "al soltar, el que esperaba entra");
        assertEquals(0, c.tam(), "no quedan celdas ocupadas");
    }

    @Test
    void dosCentrosSeparadosNoSeEstorban() throws Exception {
        PastorBomba.Celdas c = new PastorBomba.Celdas();
        c.bloquear(PastorBomba.celdasDe(new ChunkPos(0, 0), 1));

        // Chebyshev 3 => regiones de escritura DISJUNTAS => no bloquea (no se pierde paralelismo).
        AtomicBoolean entro = new AtomicBoolean();
        AtomicInteger ms = new AtomicInteger(-1);
        Thread t = new Thread(() -> {
            long t0 = System.nanoTime();
            c.bloquear(PastorBomba.celdasDe(new ChunkPos(3, 0), 1));
            ms.set((int) ((System.nanoTime() - t0) / 1_000_000L));
            entro.set(true);
            c.soltar();
        }, "t-bomba-claim2");
        t.setDaemon(true);
        t.start();
        t.join(3_000L);

        assertTrue(entro.get(), "a distancia 3 el claim entra en el acto");
        assertTrue(ms.get() < 500, "no debe esperar: entro en " + ms.get() + " ms");
        c.soltar();
        assertEquals(0, c.tam(), "todo suelto");
    }

    @Test
    void elRadioDeEscrituraSaleDeLaPiramide() {
        assertEquals(1, PastorBomba.radioEscritura(FEATURES), "FEATURES escribe en los 8 vecinos");
        assertEquals(0, PastorBomba.radioEscritura(CARVERS), "CARVERS escribe solo su chunk");
        assertEquals(0, PastorBomba.radioEscritura(NOISE), "NOISE escribe solo su chunk");
        assertEquals(0, PastorBomba.radioEscritura(LIGHT), "LIGHT no declara radio (-1) => 0");
    }
}