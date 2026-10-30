// [DELTA] (2026-10-30) - Module: neoforge
//
// LOS UNIFORMS DE LA NIEBLA (el UBO del pase de pantalla completa).
//
// El bloque GLSL (`niebla.fsh`) y este espejo tienen que coincidir EXACTAMENTE: los offsets los
// calcula `PipelineFactory` por reflexion, en el ORDEN de declaracion (std140). Los dos o
// ninguno.
//
// OJO: `MappedBuffer.putFloat(idx, f)` toma el idx como OFFSET EN BYTES (hace
// `UNSAFE.putFloat(ptr + idx)`), NO como indice de float => los 4 floats de un vec4 van a
// 0, 4, 8 y 12. Con 0/1/2/3 las escrituras 2..4 quedan DESALINEADAS y se pisan (el bug medido
// del origen del campo, `VoxelOccupancyTexture`).
package team.visceral.organellium.render.fog;

import net.vulkanmod.vulkan.util.MappedBuffer;

/**
 * [DELTA] (2026-10-30) Los numeros de la niebla en la GPU.
 *
 * <p>Clase SEPARADA de {@link Niebla} a proposito: esta aloca el {@link MappedBuffer} (LWJGL) y
 * escribe en el, y la logica de la niebla (que se puede testear en JUnit puro) esta en la otra.</p>
 */
public final class NieblaUniforms {

    /**
     * std140: dos vec4 (offsets 0 y 16), luego la mat4 (16) y el vec3 (4).
     *
     * <p>NieblaParams: x = enabled (1 = el pase aplica la niebla), y = `inicio` (bloques),
     * z = `sigma` (la extincion, 1/bloque), w = `H` (la escala de la caida por altura; 0 = sin
     * caida).</p>
     * <p>NieblaAire: rgb = el color del aire (la niebla ya oscurecida por el dial de ominouso),
     * a = reservado.</p>
     */
    private static final MappedBuffer PARAMS = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer AIRE = new MappedBuffer(4 * Float.BYTES);
    /** xyz = la posicion de la camara (mundo), w = la altura de los ojos. */
    private static final MappedBuffer CAMARA = new MappedBuffer(4 * Float.BYTES);
    /**
     * [DELTA] (2026-10-30) EL RAYO, en angulos: x = yaw, y = pitch, z = tan(FOV/2), w = aspecto.
     *
     * <p><b>POR QUE ANGULOS Y NO LA INVERSA DE LA MATRIZ</b>: la inversa de la vista-proyeccion NO
     * esta disponible en el pase. MEDIDO 30-10: {@code VRenderSystem.getMVP()} devuelve la matriz EN
     * CERO ahi (la calcula el dibujo, no antes) =&gt; su inversa sale NaN =&gt; el shader recibia NaN y
     * el pase fallaba (la red de seguridad salvaba el frame, pero no habia niebla). Con los ANGULOS
     * de la camara (yaw/pitch, que si se conocen en cualquier momento) y la linealizacion estandar de
     * la profundidad, el rayo se reconstruye SIN ninguna matriz =&gt; no hay nada que pueda llegar a
     * cero.</p>
     */
    private static final MappedBuffer RAYO = new MappedBuffer(4 * Float.BYTES);
    /**
     * [DELTA] (2026-10-30) La linealizacion de la profundidad: x = A, y = B (dist = B/(d - A)).
     * Los MISMOS numeros que usa el AA del vendor (`DepthEdgeAA.projectionTerms`), para que las dos
     * cosas midan la distancia igual.
     */
    private static final MappedBuffer AB = new MappedBuffer(4 * Float.BYTES);

    /**
     * [DELTA] (2026-10-30) EL MODO DE DEPURACION (0 = normal, 1 = el shader ENSENA lo que lee).
     *
     * <p>Con 1 el fragment escribe R = (1 - profundidad) * 1000 (el relieve del terreno), G = el
     * flag de "enabled" y B = la distancia reconstruida / 1000. Es lo UNICO que dice si la
     * profundidad que llega al shader es real, si el UBO se sube y si el pase dibuja: sin esto
     * solo hay capturas a ciegas (MEDIDO 30-10: dos horas de capturas sin ver el dato).</p>
     */
    private static final float MODO_DEBUG = leerDebug();

    private static float leerDebug() {
        try {
            return Float.parseFloat(System.getProperty("organellium.fog.debug", "0"));
        } catch (Throwable t) {
            return 0.0f;
        }
    }

    private NieblaUniforms() {
    }

    public static MappedBuffer params() {
        return PARAMS;
    }

    public static MappedBuffer aire() {
        return AIRE;
    }

    public static MappedBuffer camara() {
        return CAMARA;
    }

    public static MappedBuffer rayo() {
        return RAYO;
    }

    public static MappedBuffer ab() {
        return AB;
    }

    /** [DELTA] (2026-10-30) Vuelca los numeros del dueno al UBO (una vez por frame). */
    public static void actualizar() {
        boolean activo = Niebla.pasActivo();
        PARAMS.putFloat(0, activo ? 1.0f : 0.0f);
        PARAMS.putFloat(4, Niebla.inicio());
        PARAMS.putFloat(8, Niebla.sigma());
        PARAMS.putFloat(12, Niebla.altura());

        AIRE.putFloat(0, Niebla.aireR());
        AIRE.putFloat(4, Niebla.aireG());
        AIRE.putFloat(8, Niebla.aireB());
        AIRE.putFloat(12, MODO_DEBUG);   // el modo de depuracion viaja en el canal reservado

        // La camara: la posicion REAL (la del `Camera` de Minecraft). MEDIDO 30-10: el
        // `getCapturedCameraPos` del vendor venia a (0,0,0) en este punto => con el origen en 0 la
        // distancia salia mal. El `Camera` de Minecraft SI tiene la posicion buena en cualquier
        // momento.
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var pos = mc.gameRenderer.getMainCamera().getPosition();
            CAMARA.putFloat(0, (float) pos.x);
            CAMARA.putFloat(4, (float) pos.y);
            CAMARA.putFloat(8, (float) pos.z);
        } catch (Throwable ignored) {
            // sin camara no hay pase: se deja la anterior (el shader no llegaria a dibujar nada).
        }
        CAMARA.putFloat(12, Niebla.ojos());

        // El rayo: los ANGULOS de la camara (que si se conocen en cualquier momento) + el FOV
        // efectivo + el aspecto del framebuffer. NADA de matrices: en el pase el `MVP` del vendor
        // esta vacio (MEDIDO 30-10) y su inversa sale NaN.
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            var camara = mc.gameRenderer.getMainCamera();
            float yaw = (float) Math.toRadians(camara.getYRot());
            float pitch = (float) Math.toRadians(camara.getXRot());
            float fov = (float) Math.toRadians(mc.options.fov().get());
            var size = net.vulkanmod.vulkan.VRenderSystem.getScreenSize();
            int ancho = (int) size.getFloat(0);
            int alto = (int) size.getFloat(4);
            float aspecto = alto > 0 ? (float) ancho / (float) alto : 1.0f;
            RAYO.putFloat(0, yaw);
            RAYO.putFloat(4, pitch);
            RAYO.putFloat(8, (float) Math.tan(fov * 0.5f));
            RAYO.putFloat(12, aspecto);
        } catch (Throwable ignored) {
            // sin camara no hay rayo: el shader recibira el anterior.
        }

        // La linealizacion de la profundidad: dist = B/(d - A), con
        //   A = (2·far - near) / (2·(far - near))   B = -(far·near) / (2·(far - near))
        // (la MISMA formula que `DepthEdgeAA.projectionTerms`, pero calculada AQUI y con el far
        // RESUELTO por nosotros).
        //
        // POR QUE NO EL DEL VENDOR: MEDIDO 30-10, `GameRenderer.getDepthFar()` devolvia NaN en
        // este punto y la A/B salia NaN => la distancia del shader era NaN => el pase fallaba (y la
        // niebla "parpadeaba"). El far de la NIEBLA (la distancia de renderizacion) es el que
        // importa para la niebla; el del depth buffer solo cambia el FACTOR de escala.
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            float near = 0.05f;
            float far = mc.gameRenderer.getDepthFar();
            if (!Float.isFinite(far) || far <= near) {
                // El far del depth buffer no sirve aqui: se usa el de la renderizacion (x4, que es
                // la convencion del GameRenderer) => la escala de la distancia cambia, pero la
                // NIEBLA es una funcion suave de la distancia => el aspecto no se altera.
                far = Math.max(near + 1.0f, Niebla.vista() * 4.0f);
            }
            float denom = 2.0f * (far - near);
            AB.putFloat(0, (2.0f * far - near) / denom);
            AB.putFloat(4, -(far * near) / denom);
            AB.putFloat(8, far);   // el plano lejano (para el cielo)
        } catch (Throwable t) {
            // Sin linearizacion no hay distancia: se pone la de un plano lejano razonable.
            float near = 0.05f;
            float far = Math.max(1.0f, Niebla.vista() * 4.0f);
            float denom = 2.0f * (far - near);
            AB.putFloat(0, (2.0f * far - near) / denom);
            AB.putFloat(4, -(far * near) / denom);
            AB.putFloat(8, far);
        }
    }
}
