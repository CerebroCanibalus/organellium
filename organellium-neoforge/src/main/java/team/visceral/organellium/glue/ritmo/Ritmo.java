// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// EL RITMO: el singleplayer deja de ir un tick por detras (cadencia cliente/servidor) y las
// animaciones de entidad dejan de saltar (animacion).
//
// LA IDEA (referencia: smooth_singleplayer de MehVahdJukaar; adaptacion nuestra, sin copiar su
// codigo ni su marca): en singleplayer el cliente y el servidor integrado corren en hilos
// distintos y cada uno a su reloj. Eso produce desfase de posiciones (mobs 1-2 ticks atras),
// partial tick viejo en frames que hacen tick y animaciones que se escalonan a golpes (squish de
// slime, cuerpo de mobs).
//
// LO NUESTRO (RITMO):
//   1. CADENCIA: en singleplayer REAL (`IntegratedServer` no publicado) el cliente manda el reloj.
//      Al final de su tick suelta UN permiso; el servidor solo arranca su tick cuando lo tiene y
//      el cliente espera (con tope de 4 ticks y respaldo si el servidor se atrasa) a que el
//      servidor termine el suyo. SIN paquete de red: ambos viven en la misma JVM, asi que el
//      final de `IntegratedServer.tickServer` avisa directo (la referencia usa un payload custom;
//      aqui sobra). El partial tick se recupera al final del tick del cliente para que el frame
//      que hace tick no dibuje en el pasado.
//   2. ANIMACION: `ServerEntity` en singleplayer manda cambios cada tick (`updateInterval=1`);
//      el squish de slime/magma guarda el valor anterior (`oSquish`) y se interpola; el cuerpo de
//      los mobs sigue a la cabeza cada tick con una curva suave (smoothstep) en vez de saltos de
//      15 grados.
//
// FLAGS (archivo o -D; lo explicito manda; se aplican al reiniciar):
//   organellium.ritmo             (bool, default true)  maestro + kill-switch de mixins
//   organellium.ritmo.cadencia    (bool, default true)  cadencia cliente/servidor + partial tick
//   organellium.ritmo.animacion   (bool, default true)  intervalo server entity + squish + cuerpo
//
// ASCII puro. (o_-)
package team.visceral.organellium.glue.ritmo;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import team.visceral.organellium.glue.config.OrganelliumFlags;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * [DELTA] RITMO (2026-12-19) Estado puro de la cadencia cliente/servidor en singleplayer. (o_-)
 */
public final class Ritmo {

    public static final String CLAVE = "organellium.ritmo";
    public static final String CLAVE_CADENCIA = "organellium.ritmo.cadencia";
    public static final String CLAVE_ANIMACION = "organellium.ritmo.animacion";

    private static final boolean ACTIVO = OrganelliumFlags.getBoolean(CLAVE, true);
    private static final boolean CADENCIA = ACTIVO && OrganelliumFlags.getBoolean(CLAVE_CADENCIA, true);
    private static final boolean ANIMACION = ACTIVO && OrganelliumFlags.getBoolean(CLAVE_ANIMACION, true);

    private static final Logger LOGGER = LogManager.getLogger("Organellium");
    /** Tope de espera del cliente si el servidor no completa el tick (en ticks). (o_-) */
    public static final int MAX_ESPERA_TICKS = 4;
    /** Ticks seguidos puntuales del servidor para volver a activar la espera tras un atasco. (o_-) */
    private static final int TICKS_PARA_RECUPERAR = 60;
    /** Tope de ticks encolados que el cliente puede deberle al servidor. (o_-) */
    private static final int MAX_ENCOLADOS = 2;

    private static final Semaphore PERMISOS = new Semaphore(0);
    private static final AtomicInteger ESPERADOS = new AtomicInteger(0);
    private static volatile boolean clienteManda;
    private static volatile boolean servidorAtrasado;
    private static volatile int ticksPuntuales;
    private static volatile boolean avisado;

    private Ritmo() {
    }

    public static boolean activo() {
        return ACTIVO;
    }

    public static boolean cadenciaActiva() {
        return CADENCIA;
    }

    public static boolean animacionActiva() {
        return ANIMACION;
    }

    /** El cliente lleva el reloj del singleplayer? (o_-) */
    public static boolean clienteManda() {
        return clienteManda;
    }

    /** Arranca la cadencia (primer tick de singleplayer real): sin permisos viejos, con uno. (o_-) */
    public static void activarCadencia() {
        PERMISOS.drainPermits();
        ESPERADOS.set(0);
        servidorAtrasado = false;
        ticksPuntuales = 0;
        permitirSiguienteTickServidor();
        clienteManda = true;
        if (!avisado) {
            avisado = true;
            LOGGER.info("[ritmo] cadencia singleplayer activada: cliente y servidor alternan el tick (tope {} ticks)", MAX_ESPERA_TICKS);
        }
    }

    /** Sale del singleplayer (o el mundo no esta listo): el servidor vuelve a su reloj. (o_-) */
    public static void desactivarCadencia() {
        if (!clienteManda) {
            return;
        }
        clienteManda = false;
        PERMISOS.drainPermits();
        ESPERADOS.set(0);
        servidorAtrasado = false;
    }

    /** El cliente termino su tick: el servidor recibe un permiso si no hay demasiados encolados. (o_-) */
    public static void permitirSiguienteTickServidor() {
        if (servidorAtrasado && ++ticksPuntuales > TICKS_PARA_RECUPERAR) {
            servidorAtrasado = false;
        }
        if (ESPERADOS.get() >= MAX_ENCOLADOS) {
            return;
        }
        ESPERADOS.incrementAndGet();
        PERMISOS.release();
    }

    /**
     * El cliente debe esperar antes de tickear? Si el servidor se atrasa, se cede (la camara es
     * mas importante que un mob desincronizado) y se exige una racha de ticks puntuales para
     * volver a esperar. (o_-)
     */
    public static boolean debeEsperar() {
        if (ESPERADOS.get() <= 0) {
            return false;
        }
        servidorAtrasado = true;
        ticksPuntuales = 0;
        return false;
    }

    /** El servidor puede empezar su tick? (sin cadencia: siempre; con cadencia: con permiso). (o_-) */
    public static boolean tryStartServerTick() {
        return !clienteManda || PERMISOS.tryAcquire();
    }

    /** El servidor completo su tick: el cliente puede volver a avanzar. (o_-) */
    public static void servidorTerminoTick() {
        ESPERADOS.updateAndGet(i -> Math.max(0, i - 1));
    }

    /** Tope de espera en nanosegundos para una tasa de ticks dada. (o_-) */
    public static long maxEsperaNanos(long nanosPorTick) {
        return (long) MAX_ESPERA_TICKS * Math.max(1L, nanosPorTick);
    }

    /** Ticks que el cliente le debe al servidor (0 = puede tickear). (o_-) */
    public static int esperados() {
        return ESPERADOS.get();
    }

    /** Ticks puntuales seguidos del servidor (para la recuperacion tras atasco). (o_-) */
    public static int ticksPuntuales() {
        return ticksPuntuales;
    }

    /** El servidor se marco atrasado? (o_-) */
    public static boolean servidorAtrasado() {
        return servidorAtrasado;
    }
}
