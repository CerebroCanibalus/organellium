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
//
// [DELTA] (2026-11-01) ESPERA != TRABAJO, Y ESTA ES LA RAZON DE QUE G0 EXISTA.
// La medicion del 31-10 dio `cosecharEncolar=176 ms` SIN decir que parte era el host trabajando y
// que parte era el host MIRANDO a la GPU. Son dos problemas con dos curas opuestas (L1): si W es
// espera, acelerar el codigo de la CPU no sube la tasa ni un churro; si es trabajo, si. Por eso
// ahora hay DOS acumuladores: `marcar` (el host hace algo) y `marcarEspera` (el host se queda
// parado). La linea los publica separados y el criterio es mirar el ratio, no el total. (x_x)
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
 *   G0.marcar("sembrar", g0);          // el host TRABAJA
 *
 *   long g1 = G0.t0();
 *   ... clWaitForEvents / sleep / readback ...
 *   G0.marcarEspera("esperaAlturas", g1);   // el host ESPERA (L1)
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

    /** [DELTA] Los acumuladores de TRABAJO por nombre. Solo se toca con la bandera encendida. (o_-) */
    private static final Map<String, Acum> ACUM = new ConcurrentHashMap<>(16);

    /**
     * [DELTA] (2026-11-01) Los acumuladores de ESPERA, aparte. Un sitio que espera se marca con
     * {@link #marcarEspera}: son los `clFinish`/`clWaitForEvents`/lecturas bloqueantes y el bucle
     * que duerme esperando al latido. Mezclarlos con el trabajo era lo que hacia ilegible el
     * numero: "176 ms" no dice si hay que optimizar codigo o quitar una barrera. (μ_μ)
     */
    private static final Map<String, Acum> ESPERA = new ConcurrentHashMap<>(8);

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
        acumular(ACUM, nombre, t0);
    }

    /**
     * [DELTA] (2026-11-01) Cierra un tramo de ESPERA: el host estaba parado mirando a la GPU (o
     * durmiendo esperando a otro hilo). Va en su propio acumulador porque la cura es distinta:
     * aqui no se optimiza codigo, se quita la barrera. (o_O)
     */
    public static void marcarEspera(String nombre, long t0) {
        acumular(ESPERA, nombre, t0);
    }

    /** [DELTA] El cuerpo comun de las dos marcas: con la bandera apagada no toca nada. (o_-) */
    private static void acumular(Map<String, Acum> mapa, String nombre, long t0) {
        if (!ON || t0 == 0L) {
            return;
        }
        long dt = System.nanoTime() - t0;
        Acum a = mapa.computeIfAbsent(nombre, k -> new Acum());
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
     * [DELTA] El cuerpo: `trabajo[...]` y `espera[...]`, cada grupo ordenado de MAYOR a menor
     * tiempo total. Los dos grupos van etiquetados a proposito: un numero de espera leido como
     * trabajo manda a optimizar el sitio equivocado. (o_O)
     */
    private static String cuerpo() {
        String trabajo = grupo(ACUM);
        String espera = grupo(ESPERA);
        if (trabajo.isEmpty() && espera.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(64 + trabajo.length() + espera.length());
        if (!trabajo.isEmpty()) {
            sb.append("trabajo[").append(trabajo).append(']');
        }
        if (!espera.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append("espera[").append(espera).append(']');
        }
        return sb.toString();
    }

    /** [DELTA] Un grupo ordenado por nanos TOTALES: lo que mas suma es lo que se ataca primero. (o_-) */
    private static String grupo(Map<String, Acum> mapa) {
        List<Map.Entry<String, Acum>> entradas = new ArrayList<>(mapa.entrySet());
        entradas.sort((a, b) -> Long.compare(b.getValue().ns.get(), a.getValue().ns.get()));
        StringBuilder sb = new StringBuilder(64 + entradas.size() * 24);
        for (Map.Entry<String, Acum> e : entradas) {
            long n = e.getValue().llamadas.get();
            double ms = n == 0L ? 0.0 : e.getValue().ns.get() / 1_000_000.0 / n;
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(formatear(e.getKey(), ms, n));
        }
        return sb.toString();
    }

    /**
     * [DELTA] (2026-11-01) UNA entrada del informe: {@code nombre=<ms medios>/<llamadas>}.
     *
     * <p>Es publica y pura a proposito: es el CONTRATO de la linea `[g0]`, y el unico sitio donde
     * se puede colar el landmine del idioma. En un Windows en espanol `%.2f` pone COMA decimal y
     * la linea deja de ser parseable => por eso `Locale.ROOT` y por eso hay un test que lo fija.
     * (x_x)</p>
     */
    public static String formatear(String nombre, double msMedio, long llamadas) {
        return nombre + '=' + String.format(Locale.ROOT, "%.2f", msMedio) + '/' + llamadas;
    }
}
