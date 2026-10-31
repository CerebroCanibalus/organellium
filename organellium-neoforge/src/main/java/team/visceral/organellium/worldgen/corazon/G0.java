// [DELTA] (2026-10-30, G0) - Module: neoforge
//
// G0: LA ATRIBUCION POR METODO DEL WORLDGEN.
//
// EL HUECO QUE CIERRA. Hoy se sabe cuanto cuesta cada ETAPA por chunk (FEATURES 9,15 ms,
// CARVERS 4,08, SS 3,01, NOISE 2,90, SURFACE 0,39, BIOMES 0,03) pero NO cual de NUESTROS
// metodos se lleva ese tiempo dentro de una etapa. Sin eso, cualquier optimizacion siguiente
// elige a ciegas: `aplicar` (escribir en la seccion), `caminar` (recorrer la celda), `volcar`
// (publicar), `empaquetar`, `servir` y `despachar` se confunden entre si.
//
// COMO SE ENCIENDE: `-Dorganellium.g0=true` (y `-Dorganellium.g0.cada=N`, default 64). Las dos
// claves viven en las TRES listas blancas del kts (L9/N22): sin eso el `-D` muere en el daemon
// y el banco mide dos veces el default.
//
// COSTE CERO CON LA BANDERA APAGADA. `ON` es `static final` leido una sola vez: el JIT pliega la
// rama y `t0()` devuelve 0 SIN tocar `System.nanoTime()`. Por eso `marcar` tambien rechaza
// `t0 == 0`, que es la marca de "no se abrio tramo". (o_-)
//
// LOS TRAMOS SON INCLUSIVOS (anidados), no disjuntos: `servir` contiene a `producir`, que
// contiene a `sembrar`/`cosechar`, que contienen a `enviar`/`cosecharEncolar`, que contienen a
// `tablasRinon`. Cada numero se compara con SU PADRE; sumarlos entre si cuenta doble. (o_O)
package team.visceral.organellium.worldgen.corazon;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] (2026-10-30, G0) Acumuladores de tiempo POR METODO, con nombre propio.
 *
 * <p>Uso en el punto caliente (dos lineas, ninguna cuando la bandera esta apagada):
 * <pre>
 *   long g0 = G0.t0();
 *   ... trabajo ...
 *   G0.marcar("sembrar", g0);
 * </pre>
 * Y una publicacion periodica: {@link #publicar(long)} desde el sitio que cuenta chunks.
 */
public final class G0 {

    /**
     * [DELTA] El interruptor. `static final` A PROPOSITO (landmine 18): si otro codigo lo
     * cambiara antes del primer uso, el valor leido una vez mandaria para siempre y el A/B
     * correria dos veces la misma configuracion. (x_x)
     */
    public static final boolean ON = Boolean.parseBoolean(
            System.getProperty("organellium.g0", "false"));

    /** [DELTA] Cada cuantos chunks se publica la linea `[g0]`. (o_-) */
    private static final int CADA = Math.max(1, Integer.getInteger("organellium.g0.cada", 64));

    /** [DELTA] Un acumulador: nanos totales y numero de llamadas. (o_-) */
    private static final class Acum {
        private final AtomicLong ns = new AtomicLong();
        private final AtomicLong llamadas = new AtomicLong();
    }

    /** [DELTA] Los acumuladores por nombre. Solo se toca con la bandera encendida. (o_-) */
    private static final Map<String, Acum> ACUM = new ConcurrentHashMap<>(16);

    private G0() {
    }

    /**
     * [DELTA] Abre un tramo. Con la bandera apagada devuelve 0 y NO se lee el reloj: es la
     * garantia de "ni una llamada a nanoTime" de la tarea. (o_-)
     */
    public static long t0() {
        return ON ? System.nanoTime() : 0L;
    }

    /**
     * [DELTA] Cierra el tramo abierto con {@link #t0()}. Un `t0` de 0 significa "no se abrio"
     * (bandera apagada): se ignora, y asi los sitios con varias salidas no necesitan rama. (o_-)
     */
    public static void marcar(String nombre, long t0) {
        if (!ON || t0 == 0L) {
            return;
        }
        long dt = System.nanoTime() - t0;
        Acum a = ACUM.computeIfAbsent(nombre, k -> new Acum());
        a.ns.addAndGet(dt);
        a.llamadas.incrementAndGet();
    }

    /**
     * [DELTA] Publica UNA linea `[g0] ...` cada {@code CADA} chunks.
     *
     * <p>Se llama desde el enganche con el contador de chunks servidos, que es el unico
     * denominador honesto: si el motor no sirve, no hay linea y eso ya es informacion. (o_-)
     */
    public static void publicar(long chunks) {
        if (!ON || chunks <= 0L || chunks % CADA != 0L) {
            return;
        }
        org.slf4j.LoggerFactory.getLogger("Organellium-G0").info(
                "[g0] chunks={} flag=on cada={} {}", chunks, CADA, cuerpo());
    }

    /**
     * [DELTA] El resumen para la sonda del coral (una entrada mas en su linea, o `g0=off`).
     * Contesta "que corrio" (L17): sin el `g0=` no se distingue "la sonda no midio" de "midio
     * y salio barato". (o_-)
     */
    public static String resumen() {
        if (!ON) {
            return "g0=off";
        }
        String c = cuerpo();
        // [DELTA] Sin tramos todavia no se deja un espacio colgando en la linea del coral. (o_-)
        return c.isEmpty() ? "g0=on" : "g0=on " + c;
    }

    /**
     * [DELTA] El cuerpo ordenado de MAYOR a menor tiempo total.
     *
     * <p>Formato de cada entrada: {@code nombre=<ms medios>/<llamadas> llamadas=<llamadas>}.
     * El primer numero es el tiempo MEDIO por llamada en milisegundos; el segundo, cuantas
     * veces se entro. El orden es por nanos TOTALES, que es lo que se quiere atacar. (o_-)
     */
    private static String cuerpo() {
        List<Map.Entry<String, Acum>> entradas = new ArrayList<>(ACUM.entrySet());
        // [DELTA] Orden por total: la pieza que mas suma es la que se toca primero. (o_-)
        entradas.sort((a, b) -> Long.compare(b.getValue().ns.get(), a.getValue().ns.get()));
        StringBuilder sb = new StringBuilder(64 + entradas.size() * 32);
        for (Map.Entry<String, Acum> e : entradas) {
            long n = e.getValue().llamadas.get();
            double ms = n == 0L ? 0.0 : e.getValue().ns.get() / 1_000_000.0 / n;
            // [DELTA] Locale ROOT: en un Windows en espanol `%.2f` pondria coma decimal y la
            // linea deja de ser parseable por los scripts del banco. (x_x)
            sb.append(e.getKey())
                    .append('=')
                    .append(String.format(Locale.ROOT, "%.2f", ms))
                    .append('/')
                    .append(n)
                    .append(" llamadas=")
                    .append(n)
                    .append(' ');
        }
        return sb.toString().trim();
    }
}
