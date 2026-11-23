// [DELTA] S5-D2b (2026-11-23): EL FRUSTUM EXACTO, SIN TOCAR EL VENDOR. (⌒‿⌒)
//
// QUE COMPLETA: el cono trasero de D2 cubre "detras de la camara", no "detras de una pared delante".
// Este es el predicado exacto: la seccion esta fuera del volumen de vision => no se hornea hasta que
// entre. La matriz sale del evento de render (`proj * modelView`, la MISMA que usa el bloom para
// proyectar emisores), asi que no hay que tocar `net/vulkanmod/**` (track ajeno).
//
// POR QUE JOML Y NO `Frustum` DE VANILLA: `Frustum` extrae `camX/Y/Z` de la modelView con un orden
// concreto; si el orden es otro, culla al reves y aparecen parches. `FrustumIntersection` recibe la
// MVP DIRECTA y no adivina nada. (o_-)
//
// OFF POR DEFECTO (`organellium.light.field.frustum`): la convencion de la matriz en `AFTER_SKY` hay
// que MEDIRLA con la corrida de giro antes de encenderlo. Un camino que no se enciende en una corrida
// no existe (landmine 102), pero encenderlo a ciegas es peor.
package team.visceral.organellium.render.lighting;

import org.joml.FrustumIntersection;
import org.joml.Matrix4f;

/** El volumen de vision del frame, en coordenadas de mundo, para no hornear lo que no se ve. */
public final class FrustumCampo {

    private static final FrustumIntersection INTER = new FrustumIntersection();
    private static boolean activo;

    private FrustumCampo() {
    }

    /** La MVP del frame (proyeccion x model-view). Se llama una vez por frame desde el feed. (o_-) */
    public static void actualizar(Matrix4f mvp) {
        INTER.set(mvp);
        activo = true;
    }

    /**
     * ¿el AABB de la seccion (sx,sy,sz) intersecta el volumen de vision?
     *
     * <p>Sin frustum (arranque, menu) devuelve {@code true}: NO se difiere nada. El defecto de una
     * duda es "se ve", que es el lado que no deja parches. (x_x)</p>
     */
    public static boolean visible(int sx, int sy, int sz) {
        if (!activo) {
            return true;
        }
        float minX = sx * 16.0f;
        float minY = sy * 16.0f;
        float minZ = sz * 16.0f;
        return INTER.testAab(minX, minY, minZ, minX + 16.0f, minY + 16.0f, minZ + 16.0f);
    }

    /** Otro mundo: hasta que el feed publique la MVP nueva no se difiere por frustum. (o_-) */
    public static void limpiar() {
        activo = false;
    }

    public static boolean activo() {
        return activo;
    }
}
