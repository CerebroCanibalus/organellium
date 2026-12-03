// [DELTA] S5-D2b (2026-11-23): EL FRUSTUM EXACTO, SIN TOCAR EL VENDOR. (???
//
// QUE COMPLETA: el cono trasero de D2 cubre "detras de la camara", no "detras de una pared delante"
// ni "fuera del campo de vision" (una cueva debajo del jugador no esta DETRAS, esta FUERA). Este es
// el predicado exacto: la seccion esta fuera del volumen de vision => no se hornea hasta que entre.
//
// [DELTA] LUMINA PERF (2026-12-03) **Y ESTABA MUERTO: NADIE PUBLICABA LA MATRIZ.** El grep del
// 2026-12-03 dio un solo uso (`OrganelliumField` consultando `visible`) y NINGUNA llamada a
// `actualizar`: `activo` valia false SIEMPRE, `visible` devolvia true SIEMPRE y la puerta del
// frustum no existia. El General pregunto exactamente eso: "por que horneamos todas las luces de
// las cuevas cuando el jugador todavia ni puede verlas". Aqui esta la respuesta. (x_x)
//
// LA MATRIZ: la misma que usa el TERRENO (`VRenderSystem.projectionMatrix` x model-view del evento),
// y las posiciones son RELATIVAS A LA CAMARA en este motor (ver `OrganelliumBloom:693-721`, que ya
// paga esa leccion: con la proyeccion del evento el FOV salia de 5 grados). Por eso el AABB se
// resta de la camara antes de preguntar. (o_-)
package team.visceral.organellium.render.lighting;

import org.joml.FrustumIntersection;
import org.joml.Matrix4f;

/** El volumen de vision del frame, en coordenadas de mundo, para no hornear lo que no se ve. */
public final class FrustumCampo {

    private static final FrustumIntersection INTER = new FrustumIntersection();
    private static boolean activo;
    private static double camX;
    private static double camY;
    private static double camZ;

    private FrustumCampo() {
    }

    /**
     * La MVP del frame (proyeccion x model-view, la del terreno) y la camara, que es el origen de
     * ese espacio. Se llama una vez por frame desde el feed de la luz dinamica (AFTER_SKY).
     */
    public static void actualizar(Matrix4f mvp, double camX, double camY, double camZ) {
        INTER.set(mvp);
        FrustumCampo.camX = camX;
        FrustumCampo.camY = camY;
        FrustumCampo.camZ = camZ;
        activo = true;
    }

    /**
     * ¿El AABB de la seccion (sx,sy,sz) intersecta el volumen de vision?
     *
     * <p>Sin frustum (arranque, menu) devuelve {@code true}: NO se omite nada. El defecto de una
     * duda es "se ve", que es el lado que no deja parches. (x_x)</p>
     */
    public static boolean visible(int sx, int sy, int sz) {
        if (!activo) {
            return true;
        }
        // [DELTA] LUMINA PERF (2026-12-03): el AABB en el espacio del MVP (relativo a la camara).
        float minX = (float) (sx * 16.0 - camX);
        float minY = (float) (sy * 16.0 - camY);
        float minZ = (float) (sz * 16.0 - camZ);
        return INTER.testAab(minX, minY, minZ, minX + 16.0f, minY + 16.0f, minZ + 16.0f);
    }

    /** Otro mundo: hasta que el feed publique la MVP nueva no se omite por frustum. (o_-) */
    public static void limpiar() {
        activo = false;
    }

    public static boolean activo() {
        return activo;
    }
}
