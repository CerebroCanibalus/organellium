// [DELTA] CULLING 2.0 (2026-12-20) - F0: el contrato de visibilidad de un frame.
package net.vulkanmod.render.culling;

import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.frustum.VFrustum;
import org.joml.Matrix4f;

/**
 * [DELTA] CULLING 2.0 (2026-12-20) - Estado de visibilidad del frame.
 *
 * <p>Un solo sitio publica planos, camara, distancia/niebla, generacion del grafo y estado del
 * Hi-Z. Los consumidores (terreno, entidades, BE, particulas, sombras, pases) leen de aqui o
 * declaran su propia fuente; nunca "otra casi igual". (o_O)</p>
 *
 * <p><b>Regla base</b>: desconocido = visible. Sin planos, sin dato de seccion o con modo
 * conservador, no se oculta nada. (o_-)</p>
 */
public final class VisibilityState {

    private static final float[] PLANES = new float[24];

    private static int generation;
    private static int graphFrame;
    private static double camX, camY, camZ;
    private static double planeCamX, planeCamY, planeCamZ;
    private static int renderDistanceChunks;
    private static float fogEnd;
    private static float effectiveBlocks;
    private static boolean hasPlanes;
    private static boolean conservative;
    private static String conservativeReason = "";
    private static VFrustum liveFrustum;
    private static boolean hizValid;
    private static int hizAge = Integer.MAX_VALUE;
    private static int hizGeneration = -1;

    private VisibilityState() {
    }

    /**
     * Cierre de frame: el render thread llama una vez en `setupRenderer`. Publica camara, vista,
     * niebla y planos extraidos con la convencion Gribb-Hartmann de los kernels. (o_-)
     */
    public static void beginFrame(double cameraX, double cameraY, double cameraZ,
                                  int viewChunks, float shaderFogEnd, VFrustum frustum,
                                  boolean conservador, String motivo) {
        generation++;
        camX = cameraX;
        camY = cameraY;
        camZ = cameraZ;
        renderDistanceChunks = viewChunks;
        fogEnd = shaderFogEnd;
        conservative = conservador;
        conservativeReason = motivo == null ? "" : motivo;
        liveFrustum = frustum;

        if (frustum != null) {
            Matrix4f matrix = frustum.getMatrix();
            FrustumPlanes.extract(matrix, PLANES);
            planeCamX = frustum.getCamX();
            planeCamY = frustum.getCamY();
            planeCamZ = frustum.getCamZ();
            hasPlanes = true;
        } else {
            hasPlanes = false;
        }
    }

    /** El grafo aplicado en el render thread publica su estampa de frame. (o_-) */
    public static void setGraphFrame(int frame) {
        graphFrame = frame;
    }

    public static int generation() {
        return generation;
    }

    public static int graphFrame() {
        return graphFrame;
    }

    public static double camX() {
        return camX;
    }

    public static double camY() {
        return camY;
    }

    public static double camZ() {
        return camZ;
    }

    public static int renderDistanceChunks() {
        return renderDistanceChunks;
    }

    public static float fogEnd() {
        return fogEnd;
    }

    public static float effectiveBlocks() {
        return effectiveBlocks;
    }

    public static void setEffectiveBlocks(float blocks) {
        effectiveBlocks = blocks;
    }

    public static boolean hasPlanes() {
        return hasPlanes;
    }

    public static boolean conservative() {
        return conservative;
    }

    public static String conservativeReason() {
        return conservativeReason;
    }

    public static VFrustum liveFrustum() {
        return liveFrustum;
    }

    public static float[] planes() {
        return PLANES;
    }

    /** Caja de mundo contra los planos del frame. Sin planos = visible. (o_-) */
    public static boolean boxVisibleWorld(double minX, double minY, double minZ,
                                          double maxX, double maxY, double maxZ) {
        if (!hasPlanes || conservative) {
            return true;
        }
        return FrustumPlanes.visible(planes(),
                (float) (minX - planeCamX), (float) (minY - planeCamY), (float) (minZ - planeCamZ),
                (float) (maxX - planeCamX), (float) (maxY - planeCamY), (float) (maxZ - planeCamZ));
    }

    /** La seccion fue visitada por el grafo aplicado? Sin dato = visible. (o_-) */
    public static boolean sectionVisible(RenderSection section) {
        if (section == null || graphFrame <= 0) {
            return true;
        }
        return section.getLastFrame() == graphFrame;
    }

    /** Estado del Hi-Z/heap publicado por el pase de profundidad. (o_-) */
    public static void setHizState(boolean valid, int age, int sourceGeneration) {
        hizValid = valid;
        hizAge = age;
        hizGeneration = sourceGeneration;
    }

    public static boolean hizValid() {
        return hizValid && !conservative;
    }

    public static int hizAge() {
        return hizAge;
    }

    public static int hizGeneration() {
        return hizGeneration;
    }

    /** Un Hi-Z de mas de un frame NO decide oclusion en el camino nuevo. (o_o) */
    public static boolean hizFresh(int maxAge) {
        return hizValid && !conservative && hizAge <= maxAge;
    }

    /** Suelta el contrato al salir del mundo. (o_o) */
    public static void reset() {
        graphFrame = 0;
        hasPlanes = false;
        liveFrustum = null;
        hizValid = false;
        hizAge = Integer.MAX_VALUE;
        hizGeneration = -1;
        conservative = false;
        conservativeReason = "";
    }

    // Accesores puros para tests del contrato. (o_-)
    static void setPlanesForTest(boolean present, float[] planes, double planeCamX, double planeCamY,
                                 double planeCamZ) {
        hasPlanes = present;
        if (planes != null) {
            System.arraycopy(planes, 0, PLANES, 0, Math.min(24, planes.length));
        }
        VisibilityState.planeCamX = planeCamX;
        VisibilityState.planeCamY = planeCamY;
        VisibilityState.planeCamZ = planeCamZ;
    }

    static void setGraphFrameForTest(int frame) {
        graphFrame = frame;
    }

    static void setConservativeForTest(boolean value) {
        conservative = value;
    }

    static void setHizForTest(boolean valid, int age) {
        hizValid = valid;
        hizAge = age;
    }

    static void resetForTest() {
        reset();
    }
}
