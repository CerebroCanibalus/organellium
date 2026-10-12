// [DELTA] Organellium (2026-10-12) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.shader;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Q-1: {@link SunDirectional} fija la convencion del termino direccional
 * (este=+X, cenit=+Y, amanecer t=0, mediodia t=6000) y los invariantes que
 * evitan regresiones visuales: de noche/fuera de horizonte la fuerza es 0
 * (termino inerte = look identico a vanilla) y el color es warm al horizonte,
 * blanco al cenit.
 */
class SunDirectionalTest {

    private static final float EPS = 1e-4f;
    private final float[] v = new float[3];

    @Test
    void sunriseIsEastWithZeroStrength() {
        float a = SunDirectional.angleRad(0L);
        SunDirectional.dir(a, v);
        assertEquals(1.0f, v[0], EPS, "amanecer = este (+X)");
        assertEquals(0.0f, v[1], EPS);
        assertEquals(0.0f, v[2], EPS);
        assertEquals(0.0f, SunDirectional.strength(a), EPS,
                "en el horizonte el termino queda inerte");
    }

    @Test
    void noonIsZenithFullStrength() {
        float a = SunDirectional.angleRad(6000L);
        SunDirectional.dir(a, v);
        assertEquals(0.0f, v[0], EPS);
        assertEquals(1.0f, v[1], EPS, "mediodia = cenit (+Y)");
        assertEquals(1.0f, SunDirectional.strength(a), EPS);
    }

    @Test
    void sunsetIsWestAndNightHasNoStrength() {
        float west = SunDirectional.angleRad(12000L);
        SunDirectional.dir(west, v);
        assertEquals(-1.0f, v[0], EPS, "atardecer = oeste (-X)");
        assertEquals(0.0f, SunDirectional.strength(west), EPS);
        assertEquals(0.0f, SunDirectional.strength(SunDirectional.angleRad(18000L)),
                EPS, "medianoche sin termino");
        assertEquals(0.0f, SunDirectional.strength(SunDirectional.angleRad(21000L)),
                EPS, "madrugada sin termino");
    }

    @Test
    void dayTimeWrapsAround() {
        assertEquals(SunDirectional.angleRad(1000L), SunDirectional.angleRad(25000L), EPS);
        assertEquals(SunDirectional.angleRad(23000L), SunDirectional.angleRad(-1000L), EPS,
                "dayTime negativa (comando) = modulo positivo");
    }

    @Test
    void colorIsWarmAtHorizonWhiteAtZenith() {
        SunDirectional.color(SunDirectional.angleRad(0L), v);
        assertTrue(v[0] > v[1] && v[1] > v[2], "horizonte = naranja (r>g>b): "
                + v[0] + "," + v[1] + "," + v[2]);
        SunDirectional.color(SunDirectional.angleRad(6000L), v);
        assertEquals(1.0f, v[0], EPS);
        assertEquals(1.0f, v[1], EPS, "cenit = blanco puro");
        assertEquals(1.0f, v[2], EPS);
    }
}
