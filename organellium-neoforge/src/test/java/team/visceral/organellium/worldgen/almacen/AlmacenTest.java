// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL ALMACEN. Este test ES la especificacion: el implementador no decide
// semantica, solo la cumple. Se prueba sin mundo, sin GPU y sin chunks.
//
// Lo que se fija aqui y no en un documento (porque un documento se interpreta y un assert no):
//   - identidad: pedir dos veces la misma clave devuelve LA MISMA instancia
//   - aislamiento: los niveles no colisionan entre si
//   - contabilidad: bytes() = secciones() * LodSeccion.BYTES_VACIA
//   - desalojo: LRU, y el que acabas de crear NO se desaloja nunca
//   - vida: desalojar no invalida una referencia ya entregada
//   - concurrencia: 4 hilos no pierden secciones (el coral sirve desde varios) (o_-)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.Voxel;

class AlmacenTest {

    private static final long PRESUPUESTO_HOLGADO = 1_000L * LodSeccion.BYTES_VACIA;

    /** Pedir dos veces la misma clave devuelve la misma instancia. Si no, hay dos verdades. (o_-) */
    @Test
    void mismaInstanciaSiSePideDosVeces() {
        Almacen alm = new Almacen(PRESUPUESTO_HOLGADO);

        LodSeccion a = alm.seccion(0, 0, 0, 0);
        LodSeccion b = alm.seccion(0, 0, 0, 0);

        assertSame(a, b, "la misma clave debe devolver la misma instancia");
        assertEquals(1, alm.secciones(), "no debe haber creado dos");
    }

    /** La clave lleva el nivel: dos niveles con la misma terna no son la misma seccion. (x_x) */
    @Test
    void nivelesDistintosNoColisionan() {
        Almacen alm = new Almacen(PRESUPUESTO_HOLGADO);

        LodSeccion l0 = alm.seccion(0, 3, 4, 5);
        LodSeccion l1 = alm.seccion(1, 3, 4, 5);

        assertNotNull(l0);
        assertNotNull(l1);
        assertEquals(2, alm.secciones(), "niveles distintos son secciones distintas");
        assertEquals(0, l0.lvl());
        assertEquals(1, l1.lvl());
    }

    /** Lo que el almacen dice ocupar tiene que ser lo que ocupa de verdad. (o_-) */
    @Test
    void bytesSonLosDeLasSecciones() {
        Almacen alm = new Almacen(PRESUPUESTO_HOLGADO);

        for (int i = 0; i < 5; i++) {
            alm.seccion(0, i, 0, 0);
        }

        assertEquals(5L * LodSeccion.BYTES_VACIA, alm.bytes(), "bytes = secciones * LodSeccion.BYTES_VACIA");
        assertEquals(0, alm.desalojos(), "sin presion no se desaloja nada");
    }

    /** La seccion que acabas de crear no puede ser la desalojada: seria entregar un fantasma. (o_O) */
    @Test
    void nuncaDesalojaLaRecienCreada() {
        Almacen alm = new Almacen(2L * LodSeccion.BYTES_VACIA);

        alm.seccion(0, 0, 0, 0);
        alm.seccion(0, 1, 0, 0);
        LodSeccion c = alm.seccion(0, 2, 0, 0);

        assertNotNull(alm.siExiste(0, 2, 0, 0), "la recien creada debe seguir");
        assertSame(c, alm.siExiste(0, 2, 0, 0));
        assertEquals(2, alm.secciones(), "el presupuesto se respeta");
        assertTrue(alm.desalojos() >= 1, "hubo que desalojar para caber");
    }

    /** LRU: al pedir una clave existente se marca como usada, y se desaloja la mas vieja. (o_-) */
    @Test
    void desalojaLaMenosUsada() {
        Almacen alm = new Almacen(3L * LodSeccion.BYTES_VACIA);

        alm.seccion(0, 0, 0, 0);
        alm.seccion(0, 1, 0, 0);
        alm.seccion(0, 2, 0, 0);

        // tocar la 0 => la 1 pasa a ser la mas vieja
        alm.seccion(0, 0, 0, 0);

        alm.seccion(0, 3, 0, 0);

        assertNull(alm.siExiste(0, 1, 0, 0), "la 1 era la menos usada");
        assertNotNull(alm.siExiste(0, 0, 0, 0), "la 0 se toco: sobrevive");
        assertNotNull(alm.siExiste(0, 2, 0, 0));
        assertNotNull(alm.siExiste(0, 3, 0, 0));
        assertEquals(3, alm.secciones());
    }

    /** Desalojar la saca del mapa, pero no la borra de la memoria de quien la tiene. (x_x) */
    @Test
    void desalojarNoInvalidaLaReferenciaEntregada() {
        Almacen alm = new Almacen(1L * LodSeccion.BYTES_VACIA);

        LodSeccion vieja = alm.seccion(0, 0, 0, 0);
        alm.seccion(0, 1, 0, 0); // fuerza el desalojo de la 0

        assertNull(alm.siExiste(0, 0, 0, 0), "ya no esta en el mapa");
        // pero la referencia sigue viva y usable: el mesher puede terminar su trabajo (o_-)
        // OJO: el bloque vive en los bits 27..46, no en los bajos. Un valor crudo como 0xABCDL
        // tiene bloque 0 y por tanto ES AIRE: hay que construirlo con Voxel.de(...). (x_x)
        long v = Voxel.de(7, 3, 0xF0);
        vieja.poner(1, 2, 3, v);
        assertEquals(v, vieja.obtener(1, 2, 3));
        assertEquals(1, vieja.noAire());
    }

    /**
     * LO QUE NO SE DESALOJA NUNCA: una seccion con `refs > 0`. El mesher la esta leyendo en otro
     * hilo y tirarla a mitad seria leer basura. El presupuesto se EXCEDE antes que eso. (o_O)
     */
    @Test
    void noDesalojaUnaSeccionRetenida() {
        Almacen alm = new Almacen(1L * LodSeccion.BYTES_VACIA);

        LodSeccion enUso = alm.seccion(0, 0, 0, 0);
        enUso.retener();

        alm.seccion(0, 1, 0, 0); // no puede tirar la 0: esta retenida

        assertNotNull(alm.siExiste(0, 0, 0, 0), "retenida: sobrevive");
        assertEquals(2, alm.secciones(), "se pasa del presupuesto antes que tirar algo en uso");
        assertEquals(0, alm.desalojos(), "no se desalojo nada");

        enUso.soltar();
        alm.seccion(0, 2, 0, 0); // ahora si puede tirarla
        assertTrue(alm.desalojos() >= 1, "al soltarla vuelve a ser candidata");
    }

    /** ajustar() hacia abajo desaloja hasta caber. (o_-) */
    @Test
    void ajustarDesalojaHastaCaber() {
        Almacen alm = new Almacen(PRESUPUESTO_HOLGADO);

        for (int i = 0; i < 5; i++) {
            alm.seccion(0, i, 0, 0);
        }

        alm.ajustar(1L * LodSeccion.BYTES_VACIA);

        assertEquals(1, alm.secciones(), "debe caber en el presupuesto nuevo");
        assertTrue(alm.desalojos() >= 4, "tuvo que desalojar 4");
        assertTrue(alm.bytes() <= 1L * LodSeccion.BYTES_VACIA);
    }

    /** soltar() es idempotente y no lanza con claves que no existen. (⌒‿⌒) */
    @Test
    void soltarLoQueNoExisteNoLanza() {
        Almacen alm = new Almacen(PRESUPUESTO_HOLGADO);

        alm.soltar(0, 99, 99, 99);
        alm.soltar(7, 99, 99, 99);

        assertEquals(0, alm.secciones());
    }

    /** siExiste() no crea nada: es una consulta. (o_-) */
    @Test
    void siExisteNoCrea() {
        Almacen alm = new Almacen(PRESUPUESTO_HOLGADO);

        assertNull(alm.siExiste(0, 1, 2, 3));
        assertEquals(0, alm.secciones(), "consultar no debe crear");
    }

    /** El coral sirve desde varios hilos: 4 x 100 secciones tienen que llegar todas. (o_O) */
    @Test
    void concurrenteNoPierdeSecciones() throws Exception {
        Almacen alm = new Almacen(1_000L * LodSeccion.BYTES_VACIA);
        int hilos = 4;
        int porHilo = 100;
        CountDownLatch listos = new CountDownLatch(hilos);
        CountDownLatch salida = new CountDownLatch(1);
        AtomicReference<Throwable> fallo = new AtomicReference<>();

        Thread[] ts = new Thread[hilos];
        for (int h = 0; h < hilos; h++) {
            final int id = h;
            ts[h] = new Thread(() -> {
                try {
                    listos.countDown();
                    salida.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < porHilo; i++) {
                        alm.seccion(0, id, i, 0);
                    }
                } catch (Throwable t) {
                    fallo.compareAndSet(null, t);
                }
            });
            ts[h].start();
        }

        assertTrue(listos.await(10, TimeUnit.SECONDS), "los hilos no arrancaron");
        salida.countDown();
        for (Thread t : ts) {
            t.join(20_000);
        }

        assertNull(fallo.get(), "un hilo exploto: " + fallo.get());
        assertEquals(hilos * porHilo, alm.secciones(), "se perdieron secciones en la carrera");
    }
}
