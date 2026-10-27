package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.corazon.ValvulaGate;
import team.visceral.organellium.worldgen.corazon.ValvulaGate.Gate;
import team.visceral.organellium.worldgen.corazon.ValvulaGate.Muestra;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] I5 PUERTA: <b>EL GATE DE LA VALVULA</b> (`fail` y p95, no solo el p50).
 *
 * <p>QUE SE PRUEBA: la LOGICA del gate (es aritmetica sobre numeros, se prueba offline con
 * muestras sinteticas). Lo que la puerta caza, y son los tres errores que se cometieron de verdad
 * en este proyecto:
 * <ol>
 *   <li><b>declarar "verde" mirando solo el p50</b> =&gt; aqui un p95 que sube es FAIL aunque el
 *       p50 baje;</li>
 *   <li><b>declarar "verde" con fallos</b> =&gt; `fail &gt; 0` es FAIL;</li>
 *   <li><b>declarar "verde" sin contra</b> =&gt; sin base, los gates de comparacion son
 *       NO JUZGABLE y el veredicto es INCOMPLETO (nunca PASS).</li>
 * </ol>
 * (o_O)
 */
class ValvulaGateTest {

    private static Muestra base() {
        // La base: p50 240 ms, p95 3600 ms, rate 47, 0 atascos, sin valvula (0 sombras).
        return new Muestra(1000, 0, 240, 3600, 9000, 47.0, 0, 0, 0);
    }

    private static Muestra conValvula(double p50, double p95, long fail) {
        return new Muestra(1000, fail, p50, p95, 8000, 48.0, 0, 900, 0);
    }

    @Test
    void todoBienDaPass() {
        List<Gate> gates = ValvulaGate.evaluar(conValvula(200, 2000, 0), base());
        for (Gate g : gates) {
            System.out.println("[ValvulaGateTest] " + g.texto());
        }
        assertTrue(ValvulaGate.todoPasa(gates),
                "con 0 fallos, el p95 y el p50 abajo, la tasa arriba y la sombra disparada, el "
                        + "gate tiene que dar PASS");
        assertEquals("[Valvula] VEREDICTO PASS (pass=5 fail=0 sinJuzgar=0)",
                ValvulaGate.veredicto(gates));
    }

    @Test
    void elP50BuenoNoTapaUnP95Malo() {
        // El error de la v3: el p50 mejora (180) pero la COLA empeora (p95 4200).
        List<Gate> gates = ValvulaGate.evaluar(conValvula(180, 4200, 0), base());
        Gate p95 = gates.stream().filter(g -> g.nombre().equals("P3-p95")).findFirst().orElseThrow();
        assertEquals(Boolean.FALSE, p95.pasa(),
                "un p95 peor es FAIL aunque el p50 haya bajado: el sintoma del General vive en "
                        + "la cola (mu_μ)");
        assertFalse(ValvulaGate.todoPasa(gates), "el veredicto global tiene que ser FAIL");
    }

    @Test
    void unSoloFalloEsFail() {
        List<Gate> gates = ValvulaGate.evaluar(conValvula(200, 2000, 1), base());
        Gate fail = gates.stream().filter(g -> g.nombre().equals("P0-fail")).findFirst().orElseThrow();
        assertEquals(Boolean.FALSE, fail.pasa(), "1 fallo es FAIL (el gate es 0, no 'pocos')");
        assertFalse(ValvulaGate.todoPasa(gates));
    }

    @Test
    void sinBaseNoSeJuzgaYElVeredictoEsIncompleto() {
        List<Gate> gates = ValvulaGate.evaluar(conValvula(200, 2000, 0), null);
        Gate p95 = gates.stream().filter(g -> g.nombre().equals("P3-p95")).findFirst().orElseThrow();
        assertNull(p95.pasa(), "sin base, el p95 NO se juzga (no se inventa un verde)");
        assertEquals("[Valvula] VEREDICTO INCOMPLETO (pass=3 fail=0 sinJuzgar=2)",
                ValvulaGate.veredicto(gates));
        assertFalse(ValvulaGate.todoPasa(gates),
                "INCOMPLETO no es PASS: un gate sin contra no puede declarar ganador");
    }

    @Test
    void unAtascoEsFail() {
        var m = new Muestra(1000, 0, 200, 2000, 8000, 48.0, 3, 900, 0);
        List<Gate> gates = ValvulaGate.evaluar(m, base());
        Gate atascos = gates.stream().filter(g -> g.nombre().equals("P5-atascos"))
                .findFirst().orElseThrow();
        assertEquals(Boolean.FALSE, atascos.pasa(), "un timeout del watchdog es FAIL");
    }

    @Test
    void unaValvulaQueNoSeDisparoNoEsUnExito() {
        // Sin sombras no se probo NADA: el gate no puede decir PASS (el "test que pasa sin que el
        // sistema haga nada").
        var m = new Muestra(1000, 0, 200, 2000, 8000, 48.0, 0, 0, 0);
        List<Gate> gates = ValvulaGate.evaluar(m, base());
        Gate sombra = gates.stream().filter(g -> g.nombre().equals("P6-sombra"))
                .findFirst().orElseThrow();
        assertEquals(Boolean.FALSE, sombra.pasa(),
                "0 sombras = la valvula no corrio => no hay nada que declarar");
    }

    @Test
    void sinMedidasNoHayGate() {
        var vacia = new Muestra(0, 0, 0, 0, 0, 0, 0, 0, 0);
        List<Gate> gates = ValvulaGate.evaluar(vacia, base());
        assertFalse(ValvulaGate.todoPasa(gates), "sin medidas el gate no puede pasar");
        assertTrue(gates.get(0).detalle().contains("sonda"),
                "el detalle tiene que decir QUE falta (la sonda [Pipeline])");
    }
}
