// [DELTA] LUMINA 2.0 P6-quater (2026-11-18) - Module: neoforge
//
// LA PUERTA DEL PRESUPUESTO DE LA GI (**L27: el color es el invariante**).
//
// QUE DEFIENDE, Y POR QUE HIZO FALTA: el A/B en caliente del 18-11 (misma sesion, cuatro fotos) dijo
// que la GI tal cual daba +52 % de luma pero las paredes pasaban de OLIVA (0,39/0,35/0,16) a **GRIS**
// (0,61/0,61/0,61), con la saturacion media de 0,176 a 0,073. El dano era doble y en cascada:
//
//   1. la GI se sumaba encima de una luz ya saturada, y la imagen del atlas (8 bits) recorta POR CANAL;
//   2. el TONO de la luz se calcula DEL PROPIO valor del atlas (`orgTonoDe(rgb) = rgb / max(rgb)`), asi
//      que un valor recortado da un tono BLANCO: la piedra gris se ilumina de blanco.
//
// LA REGLA (la del splat): `total = chosen + gi * ((1 - max(chosen)) * GI_ESCALA)`.
//
//   * el presupuesto es UN ESCALAR (el margen del canal MAS alto), no un vector: sumar una copia del
//     mismo tono escalada deja las PROPORCIONES intactas; un presupuesto por canal reparte el margen de
//     otra forma y desatura (se probo y se midio: la luma sola bajaba el dano de +52 % a +60 % de luma
//     pero las paredes seguian con r == g);
//   * con el escalar, NINGUN canal puede pasar de 1 para NINGUNA GI, por grande que sea;
//   * en la sombra (`chosen = 0`) el margen es 1 y la GI entra entera (por `GI_ESCALA`).
//
// El modelo es el de `field_splat.csh`: suma y `clamp(total, 0, 1)` al final (lo que hace la imagen).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import org.junit.jupiter.api.Test;

class GiPresupuestoTest {

    /** El escalado global del aporte, en porcentaje (ESPEJO de `GI_ESCALA` del splat). */
    private static final double ESCALA = PaseLuz.GI_ESCALA_PCT / 100.0;

    /** La antorcha, en las unidades del atlas (0..1 por canal): ambar saturado. */
    private static final double[] AMBAR = { 0.90, 0.55, 0.25 };

    /** El suelo de piedra bajo una antorcha lejana: el mismo tono, mas dim. */
    private static final double[] AMBAR_DIM = { 0.35, 0.21, 0.09 };

    private static double croma(double[] c) {
        double max = Math.max(c[0], Math.max(c[1], c[2]));
        double min = Math.min(c[0], Math.min(c[1], c[2]));
        return max <= 0.0 ? 0.0 : (max - min) / max;
    }

    private static double maxCanal(double[] c) {
        return Math.max(c[0], Math.max(c[1], c[2]));
    }

    /** La composicion del splat: `chosen + gi * (1 - max(chosen)) * escala`, y el clamp de 8 bits. */
    private static double[] componer(double[] chosen, double[] gi, boolean conPresupuesto) {
        double presupuesto = conPresupuesto
                ? Math.min(1.0, Math.max(0.0, 1.0 - maxCanal(chosen))) * ESCALA
                : 1.0;
        double[] out = new double[3];
        for (int c = 0; c < 3; c++) {
            out[c] = Math.min(1.0, chosen[c] + gi[c] * presupuesto);
        }
        return out;
    }

    private static String fmt(double[] c) {
        return String.format(Locale.ROOT, "(%.3f,%.3f,%.3f)", c[0], c[1], c[2]);
    }

    /**
     * **NO PUEDE RECORTAR, NUNCA.** Es la invariante exacta del presupuesto escalar: con cualquier GI
     * (incluso 255/255 en las tres componentes) ningun canal pasa de 1, asi que el atlas NUNCA satura y
     * el tono que se lee de el es el de la luz, no el de un valor recortado.
     */
    @Test
    void conElPresupuestoNingunCanalPuedePasarDeUno() {
        double[] giFuerte = { 1.0, 1.0, 1.0 };
        double peor = 0.0;
        for (int i = 0; i <= 20; i++) {
            double d = i / 20.0;
            double[] chosen = { 0.9 * d, 0.55 * d, 0.25 * d };
            double[] out = componer(chosen, giFuerte, true);
            peor = Math.max(peor, maxCanal(out));
        }
        System.out.printf(Locale.ROOT,
                "[gi-presupuesto] con GI al maximo, el canal mas alto llega a %.6f (limite 1)%n", peor);
        assertTrue(peor <= 1.0 + 1e-12,
                "el presupuesto escalar no puede dejar que el atlas sature: si satura, el tono de la"
                        + " muestra sale BLANCO y la piedra se ilumina de blanco (lo medido)");
    }

    /**
     * **EL TONO SE CONSERVA EXACTO** cuando la GI es del mismo color que la luz directa -que es el caso,
     * porque la GI es el rebote de ESA luz-. Sumar una copia escalada de la misma proporcion no puede
     * cambiar el croma; el recorte por canal, si (y encima alimenta el tono blanco).
     */
    @Test
    void conUnaGiDelMismoTonoElCromaQuedaExacto() {
        // El MISMO tono, grandisimo: EXACTAMENTE proporcional al directo (sala cerrada).
        double[] gi = { 0.70, 0.42, 0.18 };   // = AMBAR_DIM * 2
        double[] sin = componer(AMBAR_DIM, gi, false);
        double[] con = componer(AMBAR_DIM, gi, true);
        System.out.printf(Locale.ROOT,
                "[gi-presupuesto] directa %s croma=%.3f%n"
                        + "                 sin presupuesto %s croma=%.3f%n"
                        + "                 con presupuesto %s croma=%.3f%n",
                fmt(AMBAR_DIM), croma(AMBAR_DIM), fmt(sin), croma(sin), fmt(con), croma(con));
        assertEquals(croma(AMBAR_DIM), croma(con), 1.0e-9,
                "con el presupuesto ESCALAR el croma queda EXACTO (se suma una copia del mismo tono)");
        assertTrue(croma(sin) < croma(AMBAR_DIM),
                "y sin el presupuesto el recorte ya lo mueve (menos, pero lo mueve)");
    }

    /**
     * **Y SI LA GI LLEGA BLANCA -el caso que se midio- el presupuesto es la diferencia entre perder el
     * color y no perderlo.** Un valor saturado en el atlas se lee como tono BLANCO (`orgTonoDe`
     * normaliza por el canal mas alto), asi que la desaturacion se retroalimenta: cuanto antes se corta
     * el recorte, menos blanco se lee.
     */
    @Test
    void conUnaGiBlancaelPresupuestoConservaMuchoMasCroma() {
        double[] giBlanca = { 0.62, 0.62, 0.62 };
        double[] sin = componer(AMBAR_DIM, giBlanca, false);
        double[] con = componer(AMBAR_DIM, giBlanca, true);
        System.out.printf(Locale.ROOT,
                "[gi-presupuesto] gi BLANCA: sin %s croma=%.3f ; con %s croma=%.3f%n",
                fmt(sin), croma(sin), fmt(con), croma(con));
        assertTrue(croma(con) > 1.3 * croma(sin), String.format(Locale.ROOT,
                "el presupuesto tiene que conservar bastante mas croma con una GI blanca"
                        + " (%.3f contra %.3f)", croma(con), croma(sin)));
    }

    /** **LA GI ENTRA ENTERA EN LA SOMBRA** (escalada): donde no hay luz directa, el margen es 1. */
    @Test
    void enLaSombraLaGiEntraEntera() {
        double[] negro = { 0.0, 0.0, 0.0 };
        double[] gi = { 0.08, 0.05, 0.02 };
        double[] out = componer(negro, gi, true);
        System.out.printf(Locale.ROOT,
                "[gi-presupuesto] en la sombra: gi %s -> %s (margen = 1, escala = %.2f)%n",
                fmt(gi), fmt(out), ESCALA);
        for (int c = 0; c < 3; c++) {
            assertEquals(gi[c] * ESCALA, out[c], 1.0e-12,
                    "en la sombra el unico factor es la escala global de la GI");
        }
    }

    /** El presupuesto es CONTINUO y MONOTONO: no puede haber un escalon en el borde del charco. */
    @Test
    void elPresupuestoEsContinuoYMonotono() {
        double[] gi = { 0.30, 0.18, 0.08 };
        double anterior = -1.0;
        double mayorSalto = 0.0;
        for (int i = 0; i <= 200; i++) {
            double d = i / 200.0;
            double[] chosen = { AMBAR[0] * d, AMBAR[1] * d, AMBAR[2] * d };
            double[] out = componer(chosen, gi, true);
            double v = out[0] * 0.299 + out[1] * 0.587 + out[2] * 0.114;
            if (anterior >= 0.0) {
                mayorSalto = Math.max(mayorSalto, Math.abs(v - anterior));
                assertTrue(v >= anterior - 1.0e-12,
                        "el brillo total no puede bajar al subir la luz directa (seria un escalon)");
            }
            anterior = v;
        }
        System.out.printf(Locale.ROOT,
                "[gi-presupuesto] mayor salto entre pasos de 0,5 %% de luz directa: %.4f%n",
                mayorSalto);
        assertTrue(mayorSalto < 0.02,
                "sin escalones: el presupuesto atenua la GI de forma continua");
    }

    /**
     * **LA GI NO RECLAMA AUTORIDAD** (ley de la composicion, medida el 18-11).
     *
     * <p>La autoridad (`outv.a`) decide cuanta luz de VANILLA se sustituye por la nuestra. Escribirla
     * desde `total` (que incluye la GI) hacia que la GI se apropiara de muestras donde manda el horneado
     * de vanilla: en la sala, con una fuente de nivel 15, reemplazaba un termino de nivel 15 por un
     * refino de nivel 1 y <b>OSCURECIA</b> -y como subir la escala metia mas GI, la escalera de la
     * magnitud salia INVERTIDA (40 % mas claro que 100 %)-.</p>
     *
     * <p>La autoridad la dan las piezas que SON una luz (el horneado, la dinamica, el far tier y el
     * rebote); la GI se SUMA a lo que ya es nuestro. Es una ley, asi que se fija en el TEXTO del shader
     * (como las formulas del tile): si alguien la cambia, tiene que cambiarla aqui y en el doc.</p>
     */
    @Test
    void laGiNoReclamaAutoridad() throws IOException {
        String splat = Files.readString(
                Path.of("src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh"),
                StandardCharsets.UTF_8);
        // [DELTA] S4-decies-bis (2026-11-21): LA REGLA DE HOY. El alfa se reclama por la luz DIRECTA
        // (`chosen`: el horneado o el far tier) y solo si se VE (> 3/255). El rebote y la GI se suman
        // al RGB (`outv.rgb`) pero NO dan autoridad: con la autoridad proporcional, el rebote (que
        // rodea el muro) se pintaba como si fuera luz directa y la sombra desaparecia.
        //
        // La puerta que habia aqui era la de la regla VIEJA (`nivelDeBrillo255(dot(totalSinGi`) y
        // llevaba desde S4-sexies-cuarta en rojo sin que nadie la mirase: una puerta que no se ejecuta
        // es peor que no tenerla. Ahora fija lo que el shader hace.
        //
        // OJO CON LA PROSA: los comentarios del shader CITAN el defecto (`nivelDeBrillo255(total)`,
        // `totalSinGi`), asi que se mira el CODIGO sin comentarios. Si no, la puerta se dispara con su
        // propia documentacion. (o_-)
        String codigo = splat.replaceAll("(?m)//.*$", "");
        assertTrue(codigo.contains("if (max(baked.r, max(baked.g, baked.b)) == 0u"),
                "la autoridad tiene que reclamarse por la luz DIRECTA (`chosen`) con el umbral de 3/255,"
                        + " y la señal de 'el near tier no tiene luz' es max(rgb) == 0 (el alfa es cobertura)");
        assertTrue(codigo.contains("outv.a = 255u;"),
                "y valer 255: pasar el brillo por `nivelDeBrillo255` hace que la oclusion mida 1");
        assertFalse(codigo.contains("nivelDeBrillo255(total"),
                "el alfa NO puede salir de `total`: la GI y el rebote reclamarian la autoridad de vanilla");
        assertFalse(codigo.contains("totalSinGi"),
                "`totalSinGi` era de la regla proporcional: si vuelve, volvio la autoridad del rebote");
    }

    /**
     * **LA MAGNITUD VIAJA POR EL PUSH DEL KERNEL, NO POR UNA CONSTANTE DEL SPLAT** (para poder elegirla
     * en caliente). Esta puerta fija las dos mitades: el kernel declara y aplica `escala255`, y el splat
     * NO tiene una segunda escala (dos escalas se multiplicarian y el numero dejaria de ser el elegido).
     */
    @Test
    void laMagnitudLaAplicaElKernelYElSplatSoloPoneElPresupuesto() throws IOException {
        String kernel = Files.readString(
                Path.of("src/main/resources/assets/vulkanmod/shaders/basic/field_gi/field_gi.csh"),
                StandardCharsets.UTF_8);
        String splat = Files.readString(
                Path.of("src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh"),
                StandardCharsets.UTF_8);
        assertTrue(kernel.contains("uint escala255;"),
                "el kernel de la GI tiene que recibir la magnitud por push constant (en caliente)");
        assertTrue(kernel.contains("float(pc.escala255) / 255.0"),
                "y aplicarla al valor que escribe");
        assertTrue(!splat.contains("GI_ESCALA"),
                "el splat NO puede tener su propia escala: se multiplicaria con la del kernel y el"
                        + " numero elegido no seria el que se ve");
        assertEquals(60, PaseLuz.GI_ESCALA_PCT, "el valor por defecto es 60 %");
    }
}
