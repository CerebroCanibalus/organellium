// [DELTA] S5-V3d (2026-11-23): LA PROFUNDIDAD DE VISTA, EN UN SOLO SITIO. (⌒‿⌒)
//
// POR QUE EXISTE: el `bloom_splat` necesita pasar el depth que muestrea a BLOQUES de vista, y esa
// conversion tiene DOS trampas que ya nos costaron una sesion entera:
//
//   1. LA CONVENCION DEL CLIP. Con una proyeccion de convencion GL el depth del buffer esta en
//      [0,1] pero el clip z vale [-1,1]: hay que hacer `2*d - 1`. Con una proyeccion nativa de
//      Vulkan (zZeroToOne) el buffer YA vale lo que el clip. Si se equivoca, la distancia sale
//      al DOBLE (o a la mitad) y el test de oclusion deja de culear SIN dar error: el halo sigue
//      apareciendo y el log dice que la oclusion esta activa.
//
//   2. EL SIGNO DE LA Z. `z` de vista es NEGATIVA hacia delante, asi que la distancia es `-z`.
//
// LA FORMULA (sale de despejar z en el clip, sin adivinar nada):
//      d_clip = (m22*z + m23) / (m32*z + m33)     con m32 = -1, m33 = 0
//      d_clip = -m22 + m23/z                      y con z = -dist
//      dist   = m23 / (d_clip + m22)
// Que convencion es, se deduce del PROPIO matrix: `near = m23/(m22-1)` vale `near` en GL y
// `near/2` en Vulkan-nativo, y el near de Minecraft es 0.05. Es la unica forma de no cablear la
// convencion: se mide. (o_-)
package team.visceral.organellium.render.lighting;

/** La conversion depth -> distancia de vista (bloques), espejo de `bloom_splat.csh`. */
public final class ProfundidadVista {

    /** El near de Minecraft: 0.05 en todas las versiones que tocamos. */
    public static final double NEAR_MC = 0.05;
    /** Por debajo de este `near` estimado, la proyeccion es nativa de Vulkan (zZeroToOne). */
    private static final double UMBRAL_NEAR = 0.0375;

    private ProfundidadVista() {
    }

    /**
     * @return 1 si el depth muestreado YA esta en la convencion del clip (Vulkan zZeroToOne),
     *         0 si hay que convertirlo con {@code 2*d - 1} (convencion GL).
     */
    public static double zCeroAUno(double m22, double m23) {
        double near = m23 / (m22 - 1.0);
        return Math.abs(near) < UMBRAL_NEAR ? 1.0 : 0.0;
    }

    /**
     * La distancia de vista (bloques) de un texel.
     *
     * @param d01     el valor CRUDO muestreado de la imagen de profundidad.
     * @param m22     JOML `proj.m22()`.
     * @param m23     JOML `proj.m32()` (columna 3, fila 2 = el coeficiente de z de w).
     * @param zCeroAUno el valor de {@link #zCeroAUno(double, double)}.
     * @return la distancia en bloques, o {@link Double#MAX_VALUE} si el texel no tiene geometria.
     */
    public static double distancia(double d01, double m22, double m23, double zCeroAUno) {
        double d = zCeroAUno > 0.5 ? d01 : d01 * 2.0 - 1.0;
        double den = d + m22;
        if (den >= -1.0e-6) {
            return Double.MAX_VALUE;           // plano lejano o sin geometria: no se ocluye. (o_-)
        }
        return m23 / den;
    }
}
