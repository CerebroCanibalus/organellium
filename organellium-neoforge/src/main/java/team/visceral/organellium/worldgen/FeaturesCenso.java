// [DELTA] (2026-10-28) - Module: neoforge
//
// F0-bis: CENSO de FEATURES por tipo, sin muestrear pilas.
//
// POR QUE NO EL `FeaturesProfiler`: muestrea la pila cada 5 ms y CUESTA LA MITAD DE LA TASA
// (medido 28/10: 31,1 vs 56,5 ch/s). Es L5 en estado puro: la sonda cambia el objeto que mide.
//
// ESTE instrumento cuesta DOS `System.nanoTime()` por colocacion y un `LongAdder`. No toca la
// pila, no asigna en el camino caliente y no altera el scheduling. Responde la pregunta que
// decide toda la fase S2:
//
//     ¿FEATURES es COMPUTO (el feature) o UBICACION (los modificadores)?
//
// Como se lee: `ubicacion_ms` es el total de `PlacedFeature.placeWithBiomeCheck`, que ENVUELVE al
// feature; `feature_total_ms` es la suma de `ConfiguredFeature.place`. Si `ubicacion >> feature`,
// el coste esta en los MODIFICADORES (sobre todo `BiomeFilter` -> `getNoiseBiome`) y NO en el
// feature: entonces no hay que portar ni un feature a la GPU, hay que servir el bioma como
// PRODUCTO de la celda. Al reves, si `feature_total` manda, el trabajo es el feature y se ataca
// por tipo (ores -> Polisoma, arboles -> lo ultimo). (^o^)
//
// Kill switch: -Dorganellium.features.censo=true (default OFF). Con OFF el mixin NI SE APLICA,
// asi que el coste es exactamente cero, no "casi cero". (o_-)
package team.visceral.organellium.worldgen;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeaturesCenso {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/FeaturesCenso");

    /** Se lee UNA vez al cargar la clase; con OFF el mixin no existe, asi que es redundante pero barato. */
    public static final boolean ON = Boolean.getBoolean("organellium.features.censo");

    /** Cada cuantas colocaciones se mira el reloj: 2048 es potencia de dos, la mascara es un AND. */
    private static final long VENTANA = 2048L;

    /** Un informe cada 3 s: un pregen dura 4-5 s, asi que con 20 s NUNCA disparaba. (x_x) */
    private static final long PERIODO_NS = 3_000_000_000L;

    /** Una casilla por TIPO de feature: colocaciones y nanosegundos acumulados. (mu_mu) */
    public static final class Casilla {
        final String nombre;
        final LongAdder n = new LongAdder();
        final LongAdder ns = new LongAdder();
        /** Cuantas de esas colocaciones DEVOLVIERON true (plantado de verdad). (o_-) */
        final LongAdder exitos = new LongAdder();
        /** I/O atribuido a esta feature: getBlockState + setBlock provocados DENTRO de su place. (^o^) */
        final LongAdder io = new LongAdder();

        Casilla(String nombre) {
            this.nombre = nombre;
        }

        /** Tiempo propio sin contar a los hijos. (o_-) */
        long propio() {
            return ns.sum();
        }
    }

    private static final Map<String, Casilla> REGISTRO = new ConcurrentHashMap<>();

    /**
     * `ClassValue` en vez de un mapa por clase: tras el calentamiento es una lectura de tabla sin
     * asignar, y la clave es la `Class` (no un `getName()` que crearia basura por colocacion). (o_-)
     */
    private static final ClassValue<Casilla> TIPOS = new ClassValue<>() {
        @Override
        protected Casilla computeValue(Class<?> tipo) {
            Casilla c = new Casilla(tipo.getSimpleName());
            REGISTRO.put(c.nombre, c);
            return c;
        }
    };

    /**
     * Los HIJOS: lo que ejecuta un selector DENTRO de su propio `place` (`RandomSelectorFeature`).
     *
     * <p>POR QUE HACE FALTA: medido, `RandomSelectorFeature` cuesta 425 us por llamada con solo
     * 3.283 llamadas. Ese tiempo es de un feature ANIDADO, y el censo de arriba se lo apunta al
     * padre. Sin esta tabla, "selector 30 %" no dice si son arboles, vegetacion u otra cosa, y la
     * decision de S2 se toma a ciegas. Las dos tablas NO se suman: la del padre es INCLUSIVA. (x_x)
     */
    private static final Map<String, Casilla> REGISTRO_HIJOS = new ConcurrentHashMap<>();

    private static final ClassValue<Casilla> HIJOS = new ClassValue<>() {
        @Override
        protected Casilla computeValue(Class<?> tipo) {
            Casilla c = new Casilla(">" + tipo.getSimpleName());
            REGISTRO_HIJOS.put(c.nombre, c);
            return c;
        }
    };

    /** El envoltorio entero: ubicacion + modificadores (bioma, count, filtros de altura). */
    private static final Casilla UBICACION = new Casilla("(ubicacion)");

    private static final AtomicLong COLOCACIONES = new AtomicLong();
    /** Arranca en 0 a proposito: el PRIMER cruce de ventana informa siempre, aunque el run sea corto. */
    private static final AtomicLong ULTIMO_INFORME = new AtomicLong(0L);

    private FeaturesCenso() {
    }

    /** Coste de UN feature raiz (`ConfiguredFeature.place`), con su resultado y su I/O. (^o^) */
    public static void feature(Class<?> tipo, long nanos, boolean exito, long io) {
        Casilla c = TIPOS.get(tipo);
        c.n.increment();
        c.ns.add(nanos);
        c.io.add(io);
        if (exito) {
            c.exitos.increment();
        }
        marca();
    }

    /** Coste de un feature ANIDADO (un selector ejecutando a otro). Se cuenta aparte, no se suma. (o_-) */
    public static void hijo(Class<?> tipo, long nanos) {
        Casilla c = HIJOS.get(tipo);
        c.n.increment();
        c.ns.add(nanos);
    }

    /** Coste de UNA ubicacion completa (`PlacedFeature.placeWithBiomeCheck`). (o_-) */
    public static void ubicacion(long nanos) {
        UBICACION.n.increment();
        UBICACION.ns.add(nanos);
    }

    /** Miro el reloj cada VENTANA colocaciones, no en cada una: `nanoTime` no es gratis. (x_x) */
    private static void marca() {
        long t = COLOCACIONES.incrementAndGet();
        if ((t & (VENTANA - 1L)) != 0L) {
            return;
        }
        long ahora = System.nanoTime();
        long ultimo = ULTIMO_INFORME.get();
        if (ahora - ultimo < PERIODO_NS || !ULTIMO_INFORME.compareAndSet(ultimo, ahora)) {
            return;
        }
        informe();
    }

    /** El reparto por tipo, ordenado por coste. Es la unica linea que hay que leer. (o^_^o) */
    public static void informe() {
        List<Casilla> lista = new ArrayList<>(REGISTRO.values());
        lista.sort(Comparator.comparingLong((Casilla c) -> -c.ns.sum()));

        long total = 0L;
        for (Casilla c : lista) {
            total += c.ns.sum();
        }
        long ubic = UBICACION.ns.sum();

        StringBuilder sb = new StringBuilder();
        // [DELTA] (2026-10-29) TOP configurable: con 6 fijo, MonsterRoom y otras quedaban fuera de la
        // tabla y no se podia leer su ok%. Default 6 (no cambia el coste); organellium.features.censo.top.
        int top = Math.max(1, Integer.getInteger("organellium.features.censo.top", 6));
        for (int i = 0; i < Math.min(top, lista.size()); i++) {
            Casilla c = lista.get(i);
            long ns = c.ns.sum();
            sb.append(' ').append(c.nombre).append('=')
                    .append(ms(ns)).append("ms/")
                    .append(pct(ns, total)).append("%(n=").append(c.n.sum())
                    .append(",ok=").append(c.exitos.sum()).append("/").append(pct(c.exitos.sum(), c.n.sum())).append("%")
                    .append(",io=").append(c.n.sum() == 0L ? 0L : c.io.sum() / c.n.sum())
                    .append("/col)");
        }

        // Los ANIDADOS, aparte: es lo que ejecuta un selector por dentro. NO se suma a lo de arriba.
        List<Casilla> hijos = new ArrayList<>(REGISTRO_HIJOS.values());
        hijos.sort(Comparator.comparingLong((Casilla c) -> -c.ns.sum()));
        long totalHijos = 0L;
        for (Casilla c : hijos) {
            totalHijos += c.ns.sum();
        }
        StringBuilder sbH = new StringBuilder();
        for (int i = 0; i < Math.min(5, hijos.size()); i++) {
            Casilla c = hijos.get(i);
            long ns = c.ns.sum();
            sbH.append(' ').append(c.nombre).append('=')
                    .append(ms(ns)).append("ms/")
                    .append(pct(ns, totalHijos)).append("%(n=").append(c.n.sum()).append(')');
        }

        LOGGER.info("[features] colocaciones={} ubicacion={}ms feature_total={}ms modificadores={}ms |{}",
                COLOCACIONES.get(), ms(ubic), ms(total), ms(ubic - total), sb);
        LOGGER.info("[features-anidados] total={}ms (INCLUSIVO en el padre, no sumar) |{}", ms(totalHijos), sbH);
    }

    private static String ms(long nanos) {
        return String.format(Locale.ROOT, "%.1f", nanos / 1.0e6);
    }

    private static String pct(long parte, long todo) {
        return String.format(Locale.ROOT, "%.0f", todo == 0L ? 0.0 : 100.0 * parte / todo);
    }
}