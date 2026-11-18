// [DELTA] LUMINA 2.0 P6-quater (2026-11-18) - Module: neoforge
//
// LA PUERTA DEL BRICK INTERPOLADO (el 62,5 % de la superficie del terreno, P2).
//
// QUE MIDE, Y POR QUE NO UNA CAPTURA: el borde del charco es un efecto de menos del 10 %, y el A/B en
// vivo entre sesiones no lo resuelve (landmine 138). Lo que SI se puede medir sin GPU es la
// RECONSTRUCCION: dado un perfil de luz por bloque, que valor devuelve el vertice del terreno.
//
// LAS TRES COSAS QUE TIENE QUE GARANTIZAR EL SHADER (y que aqui se miden):
//
//   1. Un perfil LINEAL se reproduce EXACTO, tambien a traves del borde entre dos bricks. Es la prueba
//      de que la rejilla esta CENTRADA en el bloque (si `fr` valiera 0 en todas partes -el defecto de
//      P5- el perfil lineal saldria a escalones y esta puerta lo diria).
//   2. Un ESCALON da UNA rampa de UN vertice, con el valor medio (0,5) justo en el borde.
//   3. El borde entre dos BRICKS es CONTINUO: el vertice del borde interpola entre el ultimo bloque de
//      un brick y el primero del siguiente. Extender la muestra del borde (clamp, lo barato) daria
//      AQUI 1,0 en vez de 0,5: un escalon cada 8 bloques. Esa es la diferencia que esta pieza compra.
//
// El modelo es el del vertex shader (`terrain.vsh`): `orgBrickDiv`/`orgBrickMod` (espejo de
// `Math.floorDiv`/`floorMod`), `bpos = floor(x/8)`, `fv = rel - 0,5`, 2 taps por eje con el brick del
// BLOQUE de cada muestra y renormlizacion si el vecino no existe.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;
import java.util.function.IntPredicate;
import java.util.function.IntToDoubleFunction;

import org.junit.jupiter.api.Test;

class BrickInterpoladoTest {

    /** Bloques por lado de un brick (espejo de `BRICK_ATLAS_LADO`). */
    private static final int LADO = 8;

    /** ESPEJO de `orgBrickDiv`: division floor por 8 (GLSL no garantiza `>>` en negativos). */
    private static int div(int v) {
        return (v >= 0) ? (v >> 3) : -(((-v) + 7) >> 3);
    }

    /** ESPEJO de `orgBrickMod`: el resto positivo 0..7. */
    private static int mod(int v) {
        return v - div(v) * LADO;
    }

    /**
     * EL VERTEX SHADER, EN JAVA (una dimension: los tres ejes son simetricos y el borde se prueba
     * cruzando bricks, que es lo que puede fallar). `existe` dice si el brick de ese bloque esta en el
     * atlas (su etiqueta casa); si no, el corner no aporta y el peso se renormaliza.
     */
    private static double reconstruir(int x, IntToDoubleFunction muestra, IntPredicate existe) {
        int bpos = Math.floorDiv(x, LADO);
        double rel = x - (double) (bpos * LADO);
        double fv = rel - 0.5;
        int i0 = (int) Math.floor(fv);
        double fr = Math.min(1.0, Math.max(0.0, fv - i0));
        double luz = 0.0;
        double wsum = 0.0;
        for (int d = 0; d < 2; d++) {
            double w = (d == 0) ? 1.0 - fr : fr;
            if (w <= 0.0) {
                continue;
            }
            int bloque = bpos * LADO + i0 + d;
            if (!existe.test(bloque)) {
                continue;
            }
            luz += muestra.applyAsDouble(bloque) * w;
            wsum += w;
        }
        return wsum > 0.0 ? luz / wsum : Double.NaN;
    }

    private static final IntPredicate TODO = b -> true;

    @Test
    void elBordeEntreDosBricksEsContinuoYNoUnEscalon() {
        // El escalon cae JUSTO en el borde entre el brick 0 (bloques 0..7) y el brick 1 (8..15).
        IntToDoubleFunction escalon = b -> b < LADO ? 0.0 : 1.0;
        double enElBorde = reconstruir(LADO, escalon, TODO);
        System.out.printf(Locale.ROOT,
                "[brick] vertice del borde entre bricks (x=%d): %.3f ; un bloque antes: %.3f ;"
                        + " uno despues: %.3f%n",
                LADO, enElBorde, reconstruir(LADO - 1, escalon, TODO),
                reconstruir(LADO + 1, escalon, TODO));
        // El vertice del borde ve el ULTIMO bloque de un brick y el PRIMERO del otro => 0,5.
        // Con la muestra extendida (clamp) dentro del brick, aqui saldria 1,0: el escalon.
        assertEquals(0.5, enElBorde, 1.0e-12,
                "el borde entre dos bricks tiene que interpolar los DOS (clamp daria 1,0: un escalon"
                        + " cada 8 bloques)");
        assertEquals(0.0, reconstruir(LADO - 1, escalon, TODO), 1.0e-12);
        assertEquals(1.0, reconstruir(LADO + 1, escalon, TODO), 1.0e-12);
    }

    @Test
    void unEscalonDaUnaRampaDeUnSoloVertice() {
        IntToDoubleFunction escalon = b -> b < LADO ? 0.0 : 1.0;
        int enRampa = 0;
        double peor = 0.0;
        for (int x = -4; x <= 20; x++) {
            double v = reconstruir(x, escalon, TODO);
            if (v > 0.0 && v < 1.0) {
                enRampa++;
                peor = Math.max(peor, Math.abs(v - 0.5));
            }
        }
        System.out.printf(Locale.ROOT,
                "[brick] vertices EN RAMPA: %d (valor %.2f) ; el resto son 0 o 1%n", enRampa, 0.5);
        assertEquals(1, enRampa,
                "el borde pasa de ESCALON a rampa de UN vertice (no dos, no medio)");
        assertEquals(0.0, peor, 1.0e-12, "y ese vertice vale 0,5 exacto");
    }

    @Test
    void unPerfilLinealSeReproduceExactoInclusoCruzandoBricks() {
        // La muestra del bloque b vale b (el valor en su CENTRO es b). El vertice de la esquina x esta
        // a media distancia entre los centros x-1 y x => tiene que dar x - 0,5.
        double peor = 0.0;
        for (int x = -40; x <= 40; x++) {
            double v = reconstruir(x, b -> b, TODO);
            peor = Math.max(peor, Math.abs(v - (x - 0.5)));
        }
        System.out.printf(Locale.ROOT,
                "[brick] perfil lineal: error maximo %.3e en x=-40..40 (6 bricks a cada lado)%n", peor);
        assertTrue(peor < 1.0e-12,
                "un perfil lineal tiene que salir EXACTO: si no, la rejilla no esta centrada en el"
                        + " bloque y esto es nearest otra vez (el defecto de P5)");
    }

    @Test
    void siElBrickVecinoNoEstaElPesoSeReparteYNoSeInventaLuz() {
        // Solo existe el brick 1 (bloques 8..15). El vertice del borde pide el bloque 7 (brick 0): no
        // esta => ese corner no aporta y el valor es el del bloque 8 tal cual (extension del borde).
        IntPredicate soloBrick1 = b -> b >= LADO && b < 2 * LADO;
        double v = reconstruir(LADO, b -> b < LADO ? 0.0 : 1.0, soloBrick1);
        System.out.printf(Locale.ROOT,
                "[brick] borde sin el brick vecino: %.3f (extension del borde, sin NaN)%n", v);
        assertEquals(1.0, v, 1.0e-12,
                "sin el vecino, el borde EXTIENDE su propia muestra (la misma caida que ya habia) en"
                        + " vez de inventar luz o dividir por cero");
        assertTrue(!Double.isNaN(v), "y nunca NaN");
    }

    /** La aritmetica del brick, contra `Math.floorDiv`/`floorMod` (la que usa `BrickPool`). */
    @Test
    void laDivisionDelBrickCoincideConJavaInclusoEnNegativo() {
        for (int b = -40; b <= 40; b++) {
            assertEquals(Math.floorDiv(b, LADO), div(b), "floorDiv de " + b);
            assertEquals(Math.floorMod(b, LADO), mod(b), "floorMod de " + b);
        }
        System.out.println("[brick] orgBrickDiv/orgBrickMod == Math.floorDiv/floorMod en -40..40");
    }
}
