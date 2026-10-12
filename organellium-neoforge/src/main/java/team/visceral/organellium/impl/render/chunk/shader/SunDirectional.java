// [DELTA] Organellium (2026-10-12) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.shader;

/**
 * Q-1 (ADR 0013 / light-quality s.1): termino direccional del sol - matematica
 * PURA (sin MC) del vector al sol, su fuerza y su color por hora del dia.
 *
 * <p>Convencion (modelo propio, sin depender de APIs de MC cuyo nombre varia
 * entre versiones): MC cuenta el dia como 0 = amanecer (sol en el horizonte
 * ESTE, +X), 6000 = mediodia (cenit), 12000 = atardecer (OESTE, -X), 18000 =
 * medianoche; el angulo avanza 2PI por ciclo de 24000 ticks:</p>
 * <ul>
 *   <li>{@code dir(a) = (cos a, sin a, 0)}: t=0 -> este; t=0.25 -> arriba;
 *       t=0.5 -> oeste.</li>
 *   <li>{@code fuerza = max(0, sin a)}: solo de dia; cae a 0 en el horizonte y
 *       de noche el termino se desactiva solo (identico a vanilla).</li>
 *   <li>color = naranja al horizonte (hora dorada) -> blanco al cenit.</li>
 * </ul>
 */
public final class SunDirectional {

    private SunDirectional() {
    }

    /** [0, 2PI) - normaliza dayTime negativa o >= 24000 (comandos / gamerule). */
    public static float angleRad(long dayTime) {
        long t = ((dayTime % 24000L) + 24000L) % 24000L;
        return (float) (t / 24000.0 * Math.PI * 2.0);
    }

    /** Direccion unitaria AL sol (mundo, Y arriba, este = +X). out = {x,y,z}. */
    public static void dir(float angleRad, float[] out) {
        out[0] = (float) Math.cos(angleRad);
        out[1] = (float) Math.sin(angleRad);
        out[2] = 0.0f;
    }

    /** 0 (noche/horizonte) .. 1 (cenit). */
    public static float strength(float angleRad) {
        return Math.max(0.0f, (float) Math.sin(angleRad));
    }

    /** Color del termino: naranja al horizonte -> blanco al cenit. out = {r,g,b}. */
    public static void color(float angleRad, float[] out) {
        float warm = 1.0f - smoothstep(0.0f, 0.35f, strength(angleRad));
        out[0] = 1.0f;
        out[1] = 1.0f - 0.45f * warm;
        out[2] = 1.0f - 0.75f * warm;
    }

    /**
     * Q-1b (2026-10-12, peticion del General): termino LUNAR. La luna siempre es
     * opuesta al sol (identidad geometrica -> se reutiliza u_SunDirView negado en
     * el shader, sin uniform de direccion propio).
     */

    /** Base del termino lunar: la luz de luna es debil (~45% del sol al pleno). */
    public static final float MOON_BASE = 0.45f;

    /** Elevacion de la luna (opuesta al sol): 0 (bajo el horizonte) .. 1 (cenit). */
    public static float moonElevation(float angleRad) {
        return Math.max(0.0f, -(float) Math.sin(angleRad));
    }

    /**
     * Plenitud 0 (luna nueva) .. 1 (llena) = la tabla "moon brightness" vanilla
     * verbatim (wiki + Script API: getMoonPhase 0=llena, 4=nueva;
     * 1,0.75,0.5,0.25,0,0.25,0.5,0.75).
     */
    public static float moonFullness(int moonPhase) {
        int p = ((moonPhase % 8) + 8) % 8;
        return Math.abs(p - 4) / 4.0f;
    }

    /** Color frio y palido del termino lunar. out = {r,g,b}. */
    public static void moonColor(float[] out) {
        out[0] = 0.72f;
        out[1] = 0.82f;
        out[2] = 1.0f;
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = Math.min(1.0f, Math.max(0.0f, (x - edge0) / (edge1 - edge0)));
        return t * t * (3.0f - 2.0f * t);
    }
}
