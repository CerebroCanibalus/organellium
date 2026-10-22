// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.corazon;

import team.visceral.organellium.worldgen.ServerChunkPipeline;
import team.visceral.organellium.worldgen.ServerChunkWaitState;
import team.visceral.organellium.worldgen.Valvula;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * [DELTA] I5: EL GATE COMPLETO DE LA VALVULA (<b>`fail` y p95</b>, no solo el p50).
 *
 * <p>EL PROBLEMA QUE ESTO CIERRA: la v3 de la valvula se declaro buena mirando <b>solo el p50</b>.
 * El sintoma del General (el "teletransporte" al cruzar la ventana) vive en la <b>COLA</b>
 * (p95/p99) y en los <b>fallos</b> (`fail`), asi que un gate que solo mira el p50 puede dar
 * "verde" con el sistema roto. Este gate <b>pre-registra</b> las condiciones (doc
 * `valvula-ss.md` §5 y §9.2) y las evalua todas:
 *
 * <table>
 *   <tr><th>gate</th><th>que exige</th></tr>
 *   <tr><td>P0 (`fail`)</td><td><b>0 fallos</b> (peticiones que no llegaron a ready)</td></tr>
 *   <tr><td>P3 (latencia)</td><td>el <b>p95 BAJA</b> contra la base (el p50 tambien se reporta)</td></tr>
 *   <tr><td>P4 (tasa)</td><td>la tasa <b>no baja</b> (el trabajo extra, si lo hay, se paga)</td></tr>
 *   <tr><td>P5 (atascos)</td><td><b>0</b> timeouts del watchdog</td></tr>
 *   <tr><td>P6 (la sombra)</td><td>la valvula <b>se disparo</b> (sombras &gt; 0) y no acumulo errores</td></tr>
 * </table>
 *
 * <p><b>SIN BASE NO SE JUZGA</b>: los gates de comparacion (P3/P4) devuelven {@code null}
 * ("no juzgable") en vez de "pasa": un verde sin contra que comparar es exactamente el error que
 * el proyecto ya pago con los "NEUTRAL" historicos.
 *
 * <p>LOS NUMEROS SALEN DE LO QUE YA EXISTE: {@link ServerChunkPipeline} (p50/p95/p99, `fail`, la
 * tasa de Little) y {@link Valvula} (sombras/errores) + el watchdog (timeouts). Este gate no
 * inventa instrumentos: <b>los junta y los juzga</b>.
 */
public final class ValvulaGate {

    private ValvulaGate() {
    }

    /**
     * [DELTA] Una lectura del sistema (los numeros del gate).
     *
     * @param atascos los timeouts del watchdog
     */
    public record Muestra(long medidas, long fail, double p50, double p95, double p99,
                          double tasa, long atascos, long sombras, long errores) {

        /** [DELTA] La lectura de lo que hay AHORA en el proceso (la usa el harness/comando). */
        public static Muestra ahora() {
            ServerChunkPipeline p = ServerChunkPipeline.getInstance();
            return new Muestra(p.medidas(), p.fallidas(), p.percentileMs(0.50),
                    p.percentileMs(0.95), p.percentileMs(0.99), p.tasa(),
                    ServerChunkWaitState.getInstance().timeoutCount(),
                    Valvula.sombras.sum(), Valvula.errores.sum());
        }

        public boolean vacia() {
            return this.medidas <= 0;
        }
    }

    /**
     * [DELTA] Un gate evaluado. {@code pasa == null} =&gt; NO JUZGABLE (falta la base o la medida).
     */
    public record Gate(String nombre, Boolean pasa, String detalle) {

        public String texto() {
            String estado = this.pasa == null ? "NO JUZGABLE" : (this.pasa ? "PASS" : "FAIL");
            return "[Valvula] GATE " + this.nombre + " = " + estado + " (" + this.detalle + ")";
        }
    }

    /**
     * [DELTA] Evalua los gates pre-registrados.
     *
     * @param sistema la corrida con la valvula
     * @param base    la corrida SIN la valvula (o {@code null} =&gt; los de comparacion no se juzgan)
     */
    public static List<Gate> evaluar(Muestra sistema, Muestra base) {
        List<Gate> out = new ArrayList<>();
        if (sistema == null || sistema.vacia()) {
            out.add(new Gate("P0", null, "sin medidas: la sonda [Pipeline] no corrio"));
            return out;
        }
        // P0: los fallos. Es el gate que la v3 no miraba.
        out.add(new Gate("P0-fail", sistema.fail() == 0,
                "fail=" + sistema.fail() + " n=" + sistema.medidas()));
        // P3: la latencia. El p95 es el que manda (el p50 se reporta al lado).
        if (base == null || base.vacia()) {
            out.add(new Gate("P3-p95", null, "sin base: p95=" + fmt(sistema.p95())
                    + "ms (p50=" + fmt(sistema.p50()) + " p99=" + fmt(sistema.p99())
                    + ") => no se juzga contra nada"));
        } else {
            out.add(new Gate("P3-p95", sistema.p95() < base.p95(),
                    "p95 " + fmt(base.p95()) + "ms -> " + fmt(sistema.p95()) + "ms"
                            + " (p50 " + fmt(base.p50()) + " -> " + fmt(sistema.p50()) + ")"));
        }
        // P4: la tasa no baja.
        if (base == null || base.vacia() || base.tasa() <= 0.0) {
            out.add(new Gate("P4-tasa", null, "tasa=" + fmt(sistema.tasa())
                    + " ch/s (sin base con tasa: no se juzga)"));
        } else {
            out.add(new Gate("P4-tasa", sistema.tasa() >= base.tasa() * 0.98,
                    "tasa " + fmt(base.tasa()) + " -> " + fmt(sistema.tasa()) + " ch/s"));
        }
        // P5: los atascos.
        out.add(new Gate("P5-atascos", sistema.atascos() == 0,
                "timeouts=" + sistema.atascos()));
        // P6: la valvula se disparo y no acumulo errores.
        out.add(new Gate("P6-sombra", sistema.sombras() > 0 && sistema.errores() == 0,
                "sombras=" + sistema.sombras() + " errores=" + sistema.errores()));
        return out;
    }

    /** [DELTA] Si TODOS los gates juzgables pasan y ninguno quedo sin juzgar. */
    public static boolean todoPasa(List<Gate> gates) {
        if (gates.isEmpty()) {
            return false;
        }
        for (Gate g : gates) {
            if (g.pasa() == null || !g.pasa()) {
                return false;
            }
        }
        return true;
    }

    /** [DELTA] La linea del veredicto (una sola, para el log y el reporte del harness). */
    public static String veredicto(List<Gate> gates) {
        int pass = 0;
        int fail = 0;
        int nc = 0;
        for (Gate g : gates) {
            if (g.pasa() == null) {
                nc++;
            } else if (g.pasa()) {
                pass++;
            } else {
                fail++;
            }
        }
        String estado = fail > 0 ? "FAIL" : (nc > 0 ? "INCOMPLETO" : "PASS");
        return "[Valvula] VEREDICTO " + estado + " (pass=" + pass + " fail=" + fail
                + " sinJuzgar=" + nc + ")";
    }

    /** [DELTA] Todo en una lista de lineas (para loguear en el cierre de la corrida). */
    public static List<String> lineas(List<Gate> gates) {
        List<String> out = new ArrayList<>();
        for (Gate g : gates) {
            out.add(g.texto());
        }
        out.add(veredicto(gates));
        return out;
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }
}
