// [DELTA] DepthEdgeAA v5 (2026-10-12): UBO del shader depth_edge_present (DOS
// vec4 std140, registrado en Uniforms.setupDefaultUniforms como "DepthEdgeParams"
// y "DepthEdgeProj"). Clase SEPARADA de DepthEdgeAA a proposito: aloca MappedBuffer
// (LWJGL) y lee Minecraft en su update(), y los tests puros de DepthEdgeAA no
// deben cargarla.
package net.vulkanmod.render.aa;

import net.minecraft.client.Minecraft;
import net.vulkanmod.vulkan.util.MappedBuffer;

public final class DepthEdgeUniforms {

    /*
     * std140: cada vec4 => offsets 0,4,8,12 dentro de su bloque de 16 bytes; los
     * dos bloques quedan en 0 y 16. El orden DEBE reflejar el bloque GLSL de
     * depth_edge_present.fsh (ver comentario de PipelineFactory).
     * DepthEdgeParams:
     *   x = enable (1 => el shader corre la rama de borde; 0 => solo copia color)
     *   y = edgeBlocksLow, z = edgeBlocksHigh (rampa smoothstep del paso en bloques)
     *   w = CURV_NOISE (piso de ruido D32 del clasificador)
     * DepthEdgeProj:
     *   x = A, y = B (linealizacion: dist_bloques = B/(d - A); ver
     *       DepthEdgeAA.projectionTerms - matriz REAL del mundo, near 0.05 +
     *       far=chunks*64 de GameRenderer 1.21.1)
     *   z = modo debug (0 off, 1 mask, 2 delta)
     *   w = reservado (0)
     */
    private static final MappedBuffer PARAMS = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer PROJ = new MappedBuffer(4 * Float.BYTES);
    // [DELTA] AA v6: kernel gaussiano tangencial (radio/sigma/strength/reservado).
    private static final MappedBuffer KERNEL = new MappedBuffer(4 * Float.BYTES);
    // [DELTA PlaneEdgeAA 2026-10-14] params de la mascara por identidad de plano:
    //   x = enabled (1 => el shader clasifica por plano, 0 => clasificador de profundidad)
    //   y = umbral de escalon en bloques (PlaneEdgeAA.stepThreshold)
    //   z = bordes perpendiculares reciben AA (0/1)
    //   w = modo debug propio (PlaneEdgeAA.DEBUG_*, 0 = off)
    private static final MappedBuffer PLANE = new MappedBuffer(4 * Float.BYTES);
    // [DELTA 2026-10-14] 5o vec4 del UBO de fxaa.fsh: flags de la fusion HQAA (x = usar el
    // alfa del mapa de SMAA como umbral del FXAA).
    private static final MappedBuffer FLAGS = new MappedBuffer(4 * Float.BYTES);

    private DepthEdgeUniforms() {
    }

    public static MappedBuffer params() {
        return PARAMS;
    }

    public static MappedBuffer proj() {
        return PROJ;
    }

    public static MappedBuffer kernel() {
        return KERNEL;
    }

    /** [DELTA PlaneEdgeAA] 4o vec4 del UBO del resolve (msaa_select.fsh). */
    public static MappedBuffer plane() {
        return PLANE;
    }

    private static int frame;

    // [DELTA v10] Motion-aware (detalle 5, docs/architecture/aa-gaussian.md): el eje
    // temporal es invencion nuestra (el autor es puramente espacial) => al moverse, la
    // seleccion debe caer al frame ACTUAL para no mostrar frames viejos (staleness). El
    // factor 0..1 lo consume el shader: sel = mix(seleccion, actual, motion).
    private static double prevCamX, prevCamY, prevCamZ;
    private static float prevYaw, prevPitch;
    private static boolean motionInit;

    private static float motionFactor() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.gameRenderer == null) {
                return 0.0f;
            }
            var cam = mc.gameRenderer.getMainCamera();
            if (cam == null) {
                return 0.0f;
            }
            var pos = cam.getPosition();
            float yaw = cam.getYRot();
            float pitch = cam.getXRot();

            if (!motionInit) {
                motionInit = true;
                prevCamX = pos.x; prevCamY = pos.y; prevCamZ = pos.z;
                prevYaw = yaw; prevPitch = pitch;
                return 0.0f;
            }

            double dx = pos.x - prevCamX;
            double dy = pos.y - prevCamY;
            double dz = pos.z - prevCamZ;
            float dyaw = Math.abs(yaw - prevYaw);
            float dpitch = Math.abs(pitch - prevPitch);

            prevCamX = pos.x; prevCamY = pos.y; prevCamZ = pos.z;
            prevYaw = yaw; prevPitch = pitch;

            double move = Math.sqrt(dx * dx + dy * dy + dz * dz);   // bloques/frame
            float rot = Math.max(dyaw, dpitch);                     // grados/frame

            // 0.05 bloques/frame o 0.5 grados/frame => movimiento pleno.
            float m = (float) Math.max(move / 0.05, rot / 0.5);
            return Math.min(1.0f, m);
        } catch (Throwable ignored) {
            return 0.0f;
        }
    }

    /**
     * [DELTA v13] Uniforms del resolve MSAA por SELECCION. MISMO buffer que el camino SSAA
     * pero con el layout del CLASIFICADOR DE CUMULOS (regla de oro del doc: NO se aliasean
     * bloques individuales):
     *   Params: x=enable, y=edgeBlocksLow, z=edgeBlocksHigh, w=CURV_NOISE
     *   Proj:   x=A, y=B, z=debug, w=skyDepth
     *   Kernel: x=nSamples, y=dither, z=phase, w=GATE (0 dormido = producto, 1 opt-in)
     * Los dos caminos son excluyentes por frame, asi que reescribir el buffer es seguro.
     */
    public static void updateMsaa() {
        float[] t = DepthEdgeAA.edgeBlocks();

        int renderDistanceChunks = 8;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                renderDistanceChunks = mc.options.getEffectiveRenderDistance();
            }
        } catch (Throwable ignored) {
        }

        // near/far del MUNDO (GameRenderer 1.21.1): near=0.05, far=chunks*64.
        float[] ab = DepthEdgeAA.projectionTerms(DepthEdgeAA.PROJECTION_NEAR,
                DepthEdgeAA.farDistance(renderDistanceChunks));

        // [DELTA 2026-10-15] BUG CORREGIDO: el enable estaba atado a GaussianAA.taaActive(), que
        // es un PROXY de "hay AA?" (active() || mode() != OFF). Con aaLevel=0 (Off) + el flag de
        // diagnostico -Dorganellium.render.msaa=N, taaActive() era FALSE => enable=0 => el shader
        // caia en su kill-switch (msaa_select.fsh:239, "fragColor = color0") => resolvia SOLO la
        // muestra 0 = CERO MSAA, en silencio. La condicion real es "hay algo que resolver", y eso
        // es exactamente AaOptions.msaa() (el unico gate de los dos callers de este update).
        // Con el tier Alto el valor es identico al viejo (msaa()==true ahi), asi que no cambia
        // nada de lo ya validado; lo que arregla es el camino de diagnostico y el combo con HQAA.
        PARAMS.putFloat(0, AaOptions.msaa()
                ? (DepthEdgeAA.responseSelect() ? 2.0f : 1.0f) : 0.0f);
        PARAMS.putFloat(4, t[0]);
        PARAMS.putFloat(8, t[1]);
        PARAMS.putFloat(12, DepthEdgeAA.curvNoise());

        PROJ.putFloat(0, ab[0]);
        PROJ.putFloat(4, ab[1]);
        PROJ.putFloat(8, DepthEdgeAA.parseDebugMode(System.getProperty(DepthEdgeAA.DEBUG_FLAG, "off")));
        // skyDepth = depth del borde REAL del terreno CON MARGEN (ver SKY_MARGIN_FACTOR:
        // sin margen el terreno del borde cae EXACTAMENTE en el umbral => la silueta
        // parpadea por bloque ahi = rejilla en el horizonte lejano). El domo de cielo
        // queda por encima del umbral.
        float zTerreno = renderDistanceChunks * 16.0f * DepthEdgeAA.SKY_MARGIN_FACTOR;
        // [DELTA 2026-10-14] w = umbral de cielo del PROMEDIO CONSCIENTE DEL CIELO, o -1
        // para DESACTIVARLO. MEDIDO EN CLIENTE (debug=change): con el skip activo el resolve
        // salteaba TODAS las muestras (MsaaDepth se leia como cielo) => counted==0 => devolvia
        // la muestra 0 => CERO AA (pantalla azul en el debug). Por eso queda APAGADO en el
        // camino de producto (mascara por plano) y se conserva el umbral real en el
        // clasificador dormido por profundidad (que lo necesita para la silueta).
        // Opt-in: -Dorganellium.render.depthEdgeAA.skySkip=true.
        PROJ.putFloat(12, PlaneEdgeAA.active() && !DepthEdgeAA.skySkip()
                ? -1.0f
                : ab[0] + ab[1] / zTerreno);

        int n = AaOptions.msaaSamples();
        KERNEL.putFloat(0, n > 1 ? n : 4);
        KERNEL.putFloat(4, AaOptions.ditherMode());
        KERNEL.putFloat(8, frame++);
        // [DELTA 2026-10-14] w = GATE del clasificador (0 = OFF, el default de producto;
        // 1 = -Dorganellium.render.depthEdgeAA=true o un debug activo). Antes aca iba el
        // piso curvRel, que el shader v15+ ni usa (el gate quedo dormido por diagnostico;
        // ver DepthEdgeAA.gateEnabled y docs/architecture/aa-gaussian.md 12).
        KERNEL.putFloat(12, DepthEdgeAA.gateEnabled() ? 1.0f : 0.0f);

        // [DELTA PlaneEdgeAA 2026-10-14] mascara por IDENTIDAD DE PLANO (ver
        // docs/architecture/aa-plane-edge.md). El shader la usa SOLO si enabled()==1;
        // con 0 corre el clasificador de profundidad de arriba, intacto.
        PLANE.putFloat(0, PlaneEdgeAA.active() ? 1.0f : 0.0f);
        PLANE.putFloat(4, PlaneEdgeAA.stepThreshold());
        PLANE.putFloat(8, PlaneEdgeAA.perpendicularAA() ? 1.0f : 0.0f);
        PLANE.putFloat(12, PlaneEdgeAA.parseDebugMode(
                System.getProperty(PlaneEdgeAA.DEBUG_FLAG, "off")));
    }

    /**
     * [DELTA 2026-10-14] Uniforms del FXAA (tier BAJO). REUSA los buffers del AA (los caminos
     * son excluyentes por frame => reescribirlos es seguro).
     *   Params: x = 1/width, y = 1/height, z = enable, w = umbral de borde
     *   Kernel: x = blend (fuerza), y = quality (iteraciones del span search),
     *           z = texelScale (paso de busqueda), w = noiseControl
     */
    public static void updateFxaa() {
        int w = 0;
        int h = 0;
        try {
            var swapChain = net.vulkanmod.vulkan.Vulkan.getSwapChain();
            if (swapChain != null) {
                w = swapChain.getWidth();
                h = swapChain.getHeight();
            }
        } catch (Throwable ignored) {
        }

        PARAMS.putFloat(0, w > 0 ? 1.0f / w : 0.0f);
        PARAMS.putFloat(4, h > 0 ? 1.0f / h : 0.0f);
        // [DELTA 2026-10-14] BUG CORREGIDO: el enable era solo AaOptions.fxaa(). Dentro de la
        // cadena HQAA el pase 3 llama a updateFxaa() con fxaa()==false (el tier es MEDIA=HQAA,
        // no el FXAA suelto) => el shader caia en su kill-switch (linea 53) y copiaba el color
        // SIN FXAA ni fusion. El AA que se veia era SOLO del pase 4 (SMAA). Ahora el enable
        // cubre los dos consumidores del pipeline.
        PARAMS.putFloat(8, (AaOptions.fxaa() || AaOptions.hqaa()) ? 1.0f : 0.0f);
        // 0.166 = FXAA_EDGE_THRESHOLD del preset "Quality" de Lottes (FXAA 3.11).
        PARAMS.putFloat(12, 0.166f);

        // 1.0 = blend pleno (HqaaFxBlend); 12 iteraciones = calidad del span search de 3.11;
        // texelScale 1.0 = paso de un texel; noiseControl 0.0 = sin recorte del blend.
        KERNEL.putFloat(0, 1.0f);
        KERNEL.putFloat(4, 12.0f);
        KERNEL.putFloat(8, 1.0f);
        KERNEL.putFloat(12, 0.0f);

        // [DELTA 2026-10-14] Flags.x = usar el alfa del mapa de SMAA como umbral (cadena HQAA).
        FLAGS.putFloat(0, AaOptions.hqaa() ? 1.0f : 0.0f);
        FLAGS.putFloat(4, 0.0f);
        FLAGS.putFloat(8, 0.0f);
        FLAGS.putFloat(12, 0.0f);
    }

    /** [DELTA 2026-10-14] 5o vec4 del UBO de fxaa.fsh (flags de la fusion HQAA). */
    public static MappedBuffer fxaaFlags() {
        return FLAGS;
    }

    // ---------------------------------------------------------------- cadena HQAA
    // [DELTA 2026-10-14] Los 3 pases de SMAA reusan los mismos buffers (los pases son
    // secuenciales dentro del frame => reescribir entre pases es seguro).

    /** Pase 1 (deteccion de bordes): Params = (1/w,1/h,enable,umbral base); Kernel = (dynamicRange, lowLuma, smallestColorStep, _). */
    public static void updateSmaaEdge(int w, int h) {
        PARAMS.putFloat(0, w > 0 ? 1.0f / w : 0.0f);
        PARAMS.putFloat(4, h > 0 ? 1.0f / h : 0.0f);
        PARAMS.putFloat(8, 1.0f);
        PARAMS.putFloat(12, 0.10f);
        KERNEL.putFloat(0, 0.15f);
        KERNEL.putFloat(4, 0.5f);
        KERNEL.putFloat(8, 1.0f / 255.0f);
        KERNEL.putFloat(12, 0.0f);
    }

    /** Pase 2 (pesos): Params = (1/w,1/h,enable,_); Kernel = (searchRadius, corners, areaRangeDiag, _). */
    public static void updateSmaaWeights(int w, int h) {
        PARAMS.putFloat(0, w > 0 ? 1.0f / w : 0.0f);
        PARAMS.putFloat(4, h > 0 ? 1.0f / h : 0.0f);
        PARAMS.putFloat(8, 1.0f);
        PARAMS.putFloat(12, 0.0f);
        KERNEL.putFloat(0, 12.0f);
        KERNEL.putFloat(4, 0.25f);
        KERNEL.putFloat(8, 12.0f);
        KERNEL.putFloat(12, 0.0f);
    }

    /** Pase 3 (mezcla): Params = (1/w,1/h,enable,_); Kernel = (noiseControl, _, _, _). */
    public static void updateSmaaBlend(int w, int h) {
        PARAMS.putFloat(0, w > 0 ? 1.0f / w : 0.0f);
        PARAMS.putFloat(4, h > 0 ? 1.0f / h : 0.0f);
        PARAMS.putFloat(8, 1.0f);
        PARAMS.putFloat(12, 0.0f);
        KERNEL.putFloat(0, 0.0f);
        KERNEL.putFloat(4, 0.0f);
        KERNEL.putFloat(8, 0.0f);
        KERNEL.putFloat(12, 0.0f);
    }

    /** Escribe los uniforms del frame (una vez por present, antes del draw). */
    public static void update() {        // [DELTA v10] Diseno nuevo: resolve por SELECCION (docs/architecture/aa-gaussian.md).
        // Params: x=enable, y=nT (temporales), z=nS (sub-posiciones por eje), w=fase.
        int[] st = GaussianAA.spatialTemporal();
        // [DELTA v11] x = enable REAL: antes era 1.0 fijo => la rama "copiar sin AA" del shader
        // era codigo muerto (el Off del menu no apagaba nada). Ahora sigue al nivel activo.
        // [DELTA 2026-10-14] x = enable del resolve GAA (depth_edge_present). Es 1 SIEMPRE
        // que este update() corre: el unico camino que lo llama (blitToSwapchain con
        // depthEdgeDepth != null) ya esta gateado por DepthEdgeAA.active() &&
        // !GaussianAA.taaActive() en DefaultMainPass.depthEdgePresentDepth.
        // BUG CORREGIDO: con el valor viejo (GaussianAA.taaActive() ? 1 : 0) el shader caia
        // en su KILL-SWITCH en TODOS los casos alcanzables (la ruta exige taaActive()==false
        // => x==0 => copiaba el color sin AA) => el GAA era INALCANZABLE por construccion.
        // [DELTA 2026-10-14] x = 2 => TAA (reproyeccion + clamping + mezcla) para el tier BAJO;
        // x = 1 => SELECCION GAA (no usado por la escalera, queda para diagnostico).
        PARAMS.putFloat(0, AaOptions.taa() ? 2.0f : 1.0f);
        // [DELTA v13] Params.y = nT (camino SSAA) o nSamples (camino MSAA): los modos son
        // excluyentes, el shader de cada camino lee el suyo.
        int msaaSamples = AaOptions.msaaSamples();
        PARAMS.putFloat(4, msaaSamples > 1 ? msaaSamples : st[1]);
        PARAMS.putFloat(8, st[0]);
        PARAMS.putFloat(12, frame++);

        // Proj: x=1/width, y=1/height, z=debug, w=motion (0..1).
        int w = 0;
        int h = 0;
        try {
            var swapChain = net.vulkanmod.vulkan.Vulkan.getSwapChain();
            if (swapChain != null) {
                w = swapChain.getWidth();
                h = swapChain.getHeight();
            }
        } catch (Throwable ignored) {
        }

        PROJ.putFloat(0, w > 0 ? 1.0f / w : 0.0f);
        PROJ.putFloat(4, h > 0 ? 1.0f / h : 0.0f);
        PROJ.putFloat(8, DepthEdgeAA.parseDebugMode(System.getProperty(DepthEdgeAA.DEBUG_FLAG, "off")));
        PROJ.putFloat(12, motionFactor()); // motion-aware (detalle 5)

        // [DELTA] AA v6: kernel gaussiano del nivel del menu (radio px / sigma / strength).
        float[] k = DepthEdgeAA.kernel();
        KERNEL.putFloat(0, k[0]);
        KERNEL.putFloat(4, k[1]);
        KERNEL.putFloat(8, k[2]);
        // [DELTA v12] KERNEL.w = dither del resolve (0 = ruido blanco del autor, 1 = IGN).
        // El cuarto campo estaba reservado (k[3] == 0.0) y el shader NO usaba el kernel.
        KERNEL.putFloat(12, AaOptions.ditherMode());
    }
}
