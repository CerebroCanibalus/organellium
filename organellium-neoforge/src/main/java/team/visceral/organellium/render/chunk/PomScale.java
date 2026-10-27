// [DELTA] Organellium (2026-10-19) - escala de POM (paralaje) del terreno, con kill-switch.
package team.visceral.organellium.render.chunk;

/**
 * Escala del POM (parallax occlusion mapping) del terreno.
 *
 * <p><b>Por que existe</b>: el POM del {@code terrain.fsh} tenia la fuerza HARDCODEADA
 * ({@code POM_DEPTH = 0.14}) y no habia forma de apagarlo desde afuera, asi que:
 * <ol>
 *   <li>no se podia hacer un A/B honesto de "esto lo causa el paralaje o lo causa la luz", y</li>
 *   <li>un jugador con una textura de mucho contraste (ladrillo, netherrack) ve la pared como una pila
 *       de cubitos extrusionados, y no tenia perilla para bajarlo.</li>
 * </ol>
 *
 * <p>El valor viaja como uniform ({@code u_OrgPom}, un float al FINAL del FragmentUbo del terreno, ver
 * {@code TerrainPipelineBase}): cambiarlo NO requiere recompilar shaders. 0 = apagado (el ray-march
 * ni se ejecuta, el guard es {@code pomStrength > 0.01}); 1 = el comportamiento historico.
 *
 * <p><b>Se lee UNA vez</b>: es una preferencia de arranque, como el resto de los flags del proyecto
 * ({@code -Dorganellium.render.pom=0.5}). (⌒‿⌒)
 */
public final class PomScale {

    /**
     * 0 = sin paralaje (DEFAULT), 1 = historico (POM_DEPTH 0.14), 2 = exagerado (solo diagnostico).
     *
     * <p><b>POR QUE EL DEFAULT ES 0 Y NO 1</b> (medido 2026-10-19 con `scripts/light_shot.ps1` +
     * `scripts/png_diff.ps1`, sala de ladrillo, camara fija, capturas cada 8 ticks):
     * <ul>
     *   <li><b>deforma la pared</b>: POM on vs off en la MISMA escena = <b>63,55% de los pixeles</b>
     *       distintos, <b>delta max 254</b> (hiladas onduladas, estrías radiales) y el termino de
     *       autosombra del relieve oscurece hasta un <b>60%</b>. Es el reporte del General: *"se ve todo
     *       cortado y como en estas formas de bloques raras"*;</li>
     *   <li><b>amplifica el movimiento de la camara</b>: dos capturas separadas 8 ticks mientras la
     *       camara se asienta (fraccion de bloque) difieren en <b>49,5% / 41,2%</b> de los pixeles; a
     *       QUIETO son <b>0,00%</b> (delta max 1) => no es ruido del shader, es que un corrimiento
     *       subpixel mueve TODO el patron de la pared. En juego la camara nunca esta quieta (bobbing) =>
     *       *"fluctuan constantemente"*;</li>
     *   <li>cuesta 48 fetches por pixel en el bucle interno.</li>
     * </ul>
     * La causa de fondo: la altura sale del <b>alpha del normal map del atlas</b>, que no es un
     * heightmap => el ray-march desplaza ruido. Se deja como perilla (`-Dorganellium.render.pom=1`)
     * para el dia que exista un heightmap de verdad (luminancia suavizada); con el atlas de vanilla
     * <b>no es un relieve: es un artefacto</b>. (o_O)
     */
    private static final float VALUE = readValue();

    private PomScale() {
    }

    private static float readValue() {
        String raw = System.getProperty("organellium.render.pom", "0.0");
        try {
            float v = Float.parseFloat(raw.trim());
            if (!(v >= 0.0f)) {          // NaN o negativo => apagado, nunca "raro"
                return 0.0f;
            }
            return Math.min(2.0f, v);
        } catch (NumberFormatException e) {
            return 1.0f;
        }
    }

    public static float value() {
        return VALUE;
    }
}
