// [DELTA] LUMINA 2.0 (2026-11-17) - lib: LA CONVERGENCIA (la calidad se compra con TIEMPO).
//
// El volumen esta anclado al mundo: una seccion que no cambia no necesita rehacerse, necesita ACUMULAR.
// Con `a = 1/frames`, tras `frames` pasos la respuesta es la de `frames` rayos por paso, con coste de uno.
// Sin ghosting: no hay reproyeccion y la camara no entra en la cuenta.
//
// TRES REGLAS que esta clase hace explicitas y `ConvergenciaTest` comprueba:
//   1. el error NO sube (monotono decreciente): si sube, hay un bug, no "ruido";
//   2. un cambio de mundo REINICIA (frames = 1 => salta al valor nuevo en un paso);
//   3. un frame barato NO tira el trabajo anterior: solo alarga la convergencia.
package team.visceral.organellium.render.lighting.lib;

public final class Convergencia {

    /** Pasos por defecto: 32 frames es medio segundo a 60 fps y da 32x rayos efectivos. (o_-) */
    public static final int FRAMES_DEFECTO = 32;

    /** Un cambio de mundo no acumula: el valor nuevo entra entero. (o_-) */
    public static final int FRAMES_REINICIO = 1;

    private Convergencia() {
    }

    /** El peso de la muestra nueva: `1/frames`, acotado a `(0,1]`. (o_-) */
    public static float peso(int frames) {
        if (frames <= 1) {
            return 1.0f;
        }
        return 1.0f / (float) frames;
    }

    /** Un paso de media exponencial sobre un escalar. (o_-) */
    public static float paso(float viejo, float nuevo, int frames) {
        float a = peso(frames);
        return viejo + (nuevo - viejo) * a;
    }

    /** Un paso sobre una terna EN EL SITIO (sin allocar en el camino caliente). (o_-) */
    public static void pasoTerna(float[] viejo, float[] nuevo, int frames) {
        float a = peso(frames);
        for (int i = 0; i < 3; i++) {
            viejo[i] = viejo[i] + (nuevo[i] - viejo[i]) * a;
        }
    }

    /** El error entre dos ternas, en RMS. (o_-) */
    public static double error(float[] a, float[] b) {
        double s = 0.0;
        for (int i = 0; i < 3; i++) {
            double d = a[i] - b[i];
            s += d * d;
        }
        return Math.sqrt(s / 3.0);
    }

    /**
     * La puerta G5: el error de este paso no puede ser mayor que el del anterior (con un margen de
     * coma flotante). Un `false` es un bug de la acumulacion, no "estadistica". (o_-)
     */
    public static boolean converge(double errorAnterior, double errorActual) {
        return errorActual <= errorAnterior + 1.0e-6 * (1.0 + Math.abs(errorAnterior));
    }

    /**
     * Ha convergido cuando la muestra nueva ya no mueve el valor: es la condicion para PERSISTIR la seccion
     * en el cache (nunca se congela un valor a medias). (o_-)
     */
    public static boolean haConvergido(float[] viejo, float[] nuevo, float umbral) {
        return error(viejo, nuevo) <= (umbral <= 0.0f ? 1.0f / 255.0f : umbral);
    }

    /** Cuantos pasos hacen falta para que la respuesta equivalga a `objetivo` muestras. (o_-) */
    public static int pasosPara(int objetivo) {
        return objetivo < 1 ? 1 : objetivo;
    }
}
