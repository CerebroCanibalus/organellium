// [DELTA] Organellium (2026-09-21) - Module: neoforge
package team.visceral.organellium.impl.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/**
 * [DELTA] Exclusion mutua REAL para las escrituras a {@code PalettedContainer} - M1' de
 * `docs/perf/plan-own-flow.md`.
 *
 * <h2>El problema que resuelve</h2>
 * El {@code ThreadingDetector} de vanilla NO es un candado: es un DETECTOR que, al ver dos
 * hilos, hace aborto mutuo Y <b>filtra el permiso del semaforo</b>:
 *
 * <pre>
 * if (!this.lock.tryAcquire()) {
 *     this.threadThatFailedToAcquire = Thread.currentThread();
 *     this.lock.acquire();        // espera al que lo tiene
 *     throw this.fullException;   // y TIRA sin soltar el permiso que acaba de adquirir
 * }
 * </pre>
 *
 * Esta escrito asi en vanilla porque asume que el juego va a crashear igual. La consecuencia
 * para nosotros: ese {@code PalettedContainer} queda <b>envenenado para siempre</b> y todo
 * acceso posterior se bloquea eternamente -> el pregen se clava con rate ~0.1 hasta comerse el
 * timeout (medido 2026-09-21: 86/4225 chunks, 901 s).
 *
 * <p>Ese diseno es IMPOSIBLE de usar para generar en paralelo: en vez de coordinar, mata la
 * corrida. Se REEMPLAZA por un mutex de verdad (regla #17: reemplazar, no interceptar).</p>
 *
 * <h2>Por que un lock GLOBAL y no uno por contenedor</h2>
 * Un lock por contenedor parece mas fino, pero {@code BulkSectionAccess} adquiere secciones
 * <b>de a una y de forma perezosa</b> (una vena de mineral cruza varias secciones del mismo
 * chunk), asi que un hilo puede quedar con {s1,s2} esperando s3 mientras otro tiene {s3}
 * esperando s1 -> <b>deadlock por orden de locks</b>. Un unico lock global no tiene orden que
 * respetar, y las secciones criticas son cortas y sin esperas (el batch de
 * {@code BulkSectionAccess} y el loop del fill), asi que retenerlo no puede bloquear a nadie
 * para siempre.
 *
 * <p>Costo esperado: las ESCRITURAS se serializan, pero el CALCULO (evaluacion de reglas,
 * muestreo de ruido) sigue en paralelo. Con el driver de vanilla las escrituras ya son seriales,
 * asi que ahi deberia costar ~0. Si el costo es alto, la refinacion es bajar a granularidad de
 * chunk en un seam donde la posicion SI se conoce ({@code WorldGenRegion.setBlock}), no aca.</p>
 *
 * <p>Flag {@code organellium.section.lock} (default OFF). Senal {@code [MixinGate]}.</p>
 */
public final class OrganelliumSectionWriteLock {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/SectionWriteLock");

    private static final int LOG_EVERY = 250_000;

    /**
     * <b>Modo de MEDICION, no de produccion.</b> Con esto el mixin aplica pero
     * {@code acquire/release} no hacen NADA: ni lock ni detector.
     *
     * <p>Sirve para una sola cosa: medir el <b>TECHO de paralelismo</b> (cuanto ganaria el driver
     * propio si el orden canonico de M3 estuviera resuelto) sin que el costo del lock contamine
     * el numero. Medido 2026-09-21: con el lock GLOBAL el pregen cae de 75.7 a ~1 ch/s (-98%),
     * porque el {@code acquire} del fill de {@code NoiseBasedChunkGenerator} se sostiene durante
     * todo el chunk y serializa TODOS los fills.</p>
     *
     * <p>NO protege nada: es una vara de medir.</p>
     */
    public static final boolean NOOP = Boolean.getBoolean("organellium.section.lock.noop");

    private static final ReentrantLock LOCK = new ReentrantLock();

    public static final LongAdder ACQUIRED = new LongAdder();
    public static final LongAdder CONTENDED = new LongAdder();
    public static final LongAdder WAIT_NANOS = new LongAdder();

    private static final AtomicLong NEXT_LOG = new AtomicLong(LOG_EVERY);

    private OrganelliumSectionWriteLock() {
    }

    /** Reemplaza a {@code ThreadingDetector.checkAndLock}. */
    public static void acquire() {
        if (NOOP) {
            return;
        }
        if (!LOCK.tryLock()) {
            // Contencion real: otro hilo esta escribiendo. Es el numero que mide el COSTO.
            long start = System.nanoTime();
            CONTENDED.increment();
            LOCK.lock();
            WAIT_NANOS.add(System.nanoTime() - start);
        }
        ACQUIRED.increment();
        if (ACQUIRED.sum() >= NEXT_LOG.get()) {
            LOGGER.info("[SectionWriteLock] {}", telemetry());
        }
    }

    /** Reemplaza a {@code ThreadingDetector.checkAndUnlock}. */
    public static void release() {
        if (NOOP) {
            return;
        }
        LOCK.unlock();
    }

    public static String telemetry() {
        long acquired = ACQUIRED.sum();
        long contended = CONTENDED.sum();
        double pct = acquired == 0 ? 0.0 : (100.0 * contended / acquired);
        return String.format(java.util.Locale.ROOT,
                "escrituras=%d conContencion=%d (%.2f%%) esperaTotal=%.1fms",
                acquired, contended, pct, WAIT_NANOS.sum() / 1_000_000.0);
    }
}
