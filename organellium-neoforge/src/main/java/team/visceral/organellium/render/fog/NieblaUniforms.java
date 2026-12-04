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
     * [DELTA] (2026-10-30) N3-SIMPLE: LA LUZ QUE IRRADIA LA NIEBLA. x = la fuerza (0 = apagada),
     * y = el alcance (bloques).
     */
    private static final MappedBuffer LUZ = new MappedBuffer(4 * Float.BYTES);
    /** [DELTA] (2026-11-01) FASE 3: EL SOL. xyz = la direccion al sol (mundo), w = la anisotropia. */
    private static final MappedBuffer SOL = new MappedBuffer(4 * Float.BYTES);
    /** [DELTA] (2026-11-01) FASE 3: EL COLOR DEL SOL (rgb) y su fuerza (w). */
    private static final MappedBuffer SOLCOLOR = new MappedBuffer(4 * Float.BYTES);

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

    /**
     * [DELTA] (2026-10-31) EL MODO "CON BLEND" = -1 (docs/plans/multipass.md, Ruta B).
     *
     * <p>Viaja en el mismo canal que el modo de depuracion ({@code NieblaAire.w}) y por eso es
     * NEGATIVO: los modos de depuracion son 1, 2 y 3 (el shader entra en el bloque de depuracion
     * con {@code > 0.5}), asi que el -1 no se confunde con ninguno y no hace falta tocar el
     * layout del UBO (el aviso N21: un miembro nuevo al final del bloque rompe el rango del
     * descriptor).</p>
     *
     * <p>QUE SIGNIFICA: el pase NO lee el color del mundo y escribe la FUENTE del blend (el aire
     * y la densidad); el hardware mezcla sobre el attachment del mundo => sin la copia de
     * pantalla completa del color.</p>
     */
    public static final float MODO_BLEND = -1.0f;

    /**
     * [DELTA] (2026-10-31) ¿El pase de la niebla va por el CAMINO CON BLEND?
     *
     * <p>Condiciones (las tres, o el camino viejo):</p>
     * <ol>
     *   <li>el flag {@code organellium.fog.blend} (ON pedido).</li>
     *   <li>NO hay modo de depuracion: los modos de depuracion PINTAIN (no son un blend) y el
     *       shader tiene que escribir el color entero.</li>
     *   <li>el motor de la niebla esta encendido (si no, no hay pase).</li>
     * </ol>
     */
    public static boolean blendActivo() {
        if (MODO_DEBUG != 0.0f) {
            return false;
        }
        if (!team.visceral.organellium.render.fog.Niebla.pasActivo()) {
            return false;
        }
        // [DELTA] (2026-10-31) EL LECTOR CANONICO del repo (`OrganelliumFlags.getBoolean`): "1",
        // "true" y "yes" = ON; "0", "false" y el resto = OFF. NO usar `!"false".equalsIgnoreCase`
        // (trataba el "0" del banco como ON => los dos brazos del A/B corrieron el MISMO camino y el
        // banco no se entero: MEDIDO 31-10) ni `Boolean.getBoolean` (solo acepta "true").
        return team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean("organellium.fog.blend", false);
    }

    /**
     * [DELTA] (2026-10-31) EL ESCALON 1b: LA PROFUNDIDAD DEL MUNDO LEIDA **EN SITIO**.
     *
     * <p><b>QUE QUITA</b>: la copia de pantalla completa de la profundidad que el pase de la niebla
     * hacia para poder samplearla (8,3 MB/frame a 1080p). En Vulkan no se puede samplear una
     * imagen que sea attachment del render pass abierto, asi que el pase se dibuja en un render pass
     * <b>SIN</b> el attachment de profundidad: con el pass principal cerrado y la imagen en
     * {@code SHADER_READ_ONLY_OPTIMAL}, se samplea la profundidad del mundo DIRECTAMENTE.</p>
     *
     * <p><b>LOS REQUISITOS</b> (si no se cumplen, el camino vuelve al de la copia):</p>
     * <ul>
     *   <li><b>dynamic rendering</b>: en la via clasica el VkFramebuffer tiene que declarar los
     *       mismos attachments que el pass, y el del framebuffer incluye la profundidad (habria que
     *       crear otro VkFramebuffer).</li>
     *   <li><b>sin MSAA</b>: con muestras multi-sampled la profundidad que se dibuja es la
     *       multi-sampled (que necesita un {@code sampler2DMS}) y su resolve no se puede perder.</li>
     * </ul>
     *
     * <p>EL FLAG: {@code organellium.fog.depthDirect}, **ON por defecto** (MEDIDO 01-11: 3 copias ->
     * 1, -66,7 % de los bytes por frame, y el resto del frame no cambia: 0,46 % con un control de
     * 0,31 %). El KILL-SWITCH es {@code -Dorganellium.fog.depthDirect=0} (el camino viejo: la
     * copia de la profundidad), por si en una GPU concreta algo va mal.</p>
     *
     * <p><b>LO QUE NO ESTA MEDIDO (y hay que decirlo)</b>: la puerta de imagen del banco
     * <b>NO puede juzgar la niebla</b> (landmine 74: la captura se toma ANTES del clear pre-mano,
     * donde corre el pase) => lo que el banco midio es que <b>el resto del frame</b> no cambia. Que
     * la niebla salga igual con la profundidad en sitio es <b>por construccion</b> (la misma imagen
     * de 1x, el mismo filtrado NEAREST, el mismo momento) y lo juzga el <b>ojo</b> en el cliente
     * vivo, no el PNG del banco.</p>
     */
    public static boolean depthDirecta() {
        if (!team.visceral.organellium.render.fog.Niebla.pasActivo()) {
            return false;
        }
        if (!net.vulkanmod.vulkan.Vulkan.DYNAMIC_RENDERING) {
            return false;
        }
        // [DELTA] (2026-11-01) ON POR DEFECTO (decision del General: "enciendelo para que revise
        // como se ve"). El lector canonico trata "0"/"false" como OFF => el kill-switch es
        // `-Dorganellium.fog.depthDirect=0`.
        return team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean("organellium.fog.depthDirect", true);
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

    /** [DELTA] (2026-11-01) FASE 3: EL SOL (la direccion y la anisotropia). */
    public static MappedBuffer sol() {
        return SOL;
    }

    /** [DELTA] (2026-11-01) FASE 3: EL COLOR DEL SOL y su fuerza. */
    public static MappedBuffer solColor() {
        return SOLCOLOR;
    }

    public static MappedBuffer luz() {
        return LUZ;
    }

    /** [DELTA] (2026-10-30) Vuelca los numeros del dueno al UBO (una vez por frame). */
    public static void actualizar() {
        boolean activo = Niebla.pasActivo();
        PARAMS.putFloat(0, activo ? 1.0f : 0.0f);
        PARAMS.putFloat(4, Niebla.inicio());
        PARAMS.putFloat(8, Niebla.fin());      // [DELTA] (2026-10-30) antes era `sigma` (ya no hay extincion)
        PARAMS.putFloat(12, Niebla.altura());

        AIRE.putFloat(0, Niebla.aireR());
        AIRE.putFloat(4, Niebla.aireG());
        AIRE.putFloat(8, Niebla.aireB());
        // [DELTA] (2026-10-31) EL MODO: el de depuracion (1/2/3) o, si no hay, el -1 del CAMINO CON
        // BLEND (docs/plans/multipass.md, Ruta B). El shader decide con este numero: si es -1,
        // escribe la fuente del blend y NO lee el color del mundo.
        AIRE.putFloat(12, MODO_DEBUG != 0.0f ? MODO_DEBUG : (blendActivo() ? MODO_BLEND : 0.0f));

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
        // [DELTA] (2026-10-30) El canal libre lleva la REFERENCIA de la caida por altura (el ojo o
        // la capa: lo decide el dial), no la altura de los ojos: el shader la necesita y los ojos
        // ya no los usa (la posicion de la camara va en xyz).
        CAMARA.putFloat(12, Niebla.ref());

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

        // [DELTA] (2026-10-30) N3-SIMPLE: la luz que irradia la niebla (la del motor de luz). Con la
        // fuerza en 0 la niebla sale EXACTAMENTE como sin luz => la puerta del A/B es el flag.
        LUZ.putFloat(0, Niebla.fuerzaLuz());
        LUZ.putFloat(4, Niebla.alcanceLuz());
        // [DELTA] (2026-11-01) FASE 2: LAS DENSIDADES DE LAS CAPAS DE NIEBLA (los huecos del
        // N3, que solo usa `.x` e `.y`): la capa de la CAPA (`.z`) y la del OJO (`.w`).
        LUZ.putFloat(8, Niebla.densidad());
        LUZ.putFloat(12, Niebla.densidad2());

        // [DELTA] (2026-11-01) FASE 3: EL SOL (la direccion, la anisotropia, el color y la fuerza).
        float[] dir = Niebla.solDireccion();
        float[] col = Niebla.solColor();
        SOL.putFloat(0, dir[0]);
        SOL.putFloat(4, dir[1]);
        SOL.putFloat(8, dir[2]);
        SOL.putFloat(12, Niebla.solAnisotropia());
        SOLCOLOR.putFloat(0, col[0]);
        SOLCOLOR.putFloat(4, col[1]);
        SOLCOLOR.putFloat(8, col[2]);
        SOLCOLOR.putFloat(12, Niebla.solFuerza());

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
            // [DELTA] (2026-11-01) EL PERFIL DEL CIELO (el `.w` de NieblaAB, que estaba libre): el
            // seno de la elevacion al que el cielo queda limpio. Sin esto el cielo no lleva
            // niebla => un corte duro en el horizonte (MEDIDO 01-11).
            AB.putFloat(12, Niebla.cielo());
        } catch (Throwable t) {
            // Sin linearizacion no hay distancia: se pone la de un plano lejano razonable.
            float near = 0.05f;
            float far = Math.max(1.0f, Niebla.vista() * 4.0f);
            float denom = 2.0f * (far - near);
            AB.putFloat(0, (2.0f * far - near) / denom);
            AB.putFloat(4, -(far * near) / denom);
            AB.putFloat(8, far);
            AB.putFloat(12, Niebla.cielo());
        }
    }
}
