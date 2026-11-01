// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.render.chunk;

import net.vulkanmod.Initializer;
import net.vulkanmod.api.LodCulling;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.memory.IndirectBuffer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

/**
 * F4 paso A: el cull de computo sobre los comandos que HOY construye la CPU.
 *
 * <p><b>Que hace y que NO hace.</b> No cambia ni un byte de lo que se dibuja: los comandos son los
 * mismos, en el mismo orden, construidos por la misma CPU. Lo unico que se anade es que la GPU
 * comprueba el frustum de cada caja y pone a cero el comando que no pasa. Sirve para PROBAR el
 * empalme completo (AABB → dispatch de computo → barrera → draw indirecto) con datos que ya sabemos
 * buenos: si el paisaje cambia, el fallo es del empalme y de nada mas.</p>
 *
 * <p><b>Por que con el frustum SOLO y las cajas infladas.</b> La CPU ya filtro frustum y oclusion, asi
 * que todo lo que llega aqui esta dentro: la comprobacion de la GPU debe decir "visible" a todo. Si
 * dijera lo contrario, hay un fallo de indices o de barreras, que es exactamente lo que se busca. Se
 * infla la caja un bloque para que una diferencia de convencion en el borde del frustum (la clase de
 * fallo que no dice nada de esto) no se confunda con un fallo real.</p>
 *
 * <p><b>Coordenadas</b>: el terreno se dibuja en espacio RELATIVO A LA CAMARA
 * ({@code terrain.vsh}: {@code wavePos = pos + CameraWorldPos}), asi que las cajas van restadas de la
 * MISMA camara que usa el shader ({@code VRenderSystem.getCapturedCameraPos}) y se multiplican por el
 * MISMO {@code MVP} del UBO. Cualquier otra fuente seria "casi la misma" y el cull tiraria geometria
 * en el borde.</p>
 */
public final class TableCull {

    /** F4-A: cull de computo sobre los comandos de la CPU. (o_o) */
    public static final boolean ENABLED = bool("organellium.render.table.cull", false);

    /** Registros de 32 B; 2 MB dan 65 536 cajas, que es holgado para un frame. (o_o) */
    private static final int AABB_BYTES_PER_FRAME = 2 * 1024 * 1024;

    /** Inflado de la caja en bloques: mata el ruido de convencion en el borde del frustum. (o_o) */
    private static final float AABB_INFLATE = 1.0f;

    private static final Matrix4f VIEW_PROJ = new Matrix4f();

    private static StorageBuffer[] aabbBuffers;
    private static int lastFrame = -1;

    private static int dispatches;
    private static boolean loggedFirst;

    // [DELTA] (2026-10-29) Sombra en CPU: la MISMA cuenta que hace el kernel, pero en Java. Sirve
    // para dar un numero donde el ojo solo da una opinion. En F4-A el resultado esperado es CERO
    // (la CPU ya filtro), y cero significa que el frame es identico por construccion. En F4-B sera
    // la referencia contra la que se compare la decision del kernel. (o_o)
    private static int commands;
    private static int shadowCulled;
    private static final float[] PLANES = new float[24];
    private static int overflows;
    private static int failures;

    private TableCull() {
    }

    /**
     * Buffer de cajas del frame actual, reiniciado al empezar frame.
     *
     * <p>NO se reutiliza el de {@code LodCulling}: son 64 KB (2 048 cajas) y un frame con mundo
     * dibujado lo pasa de largo. Y cuando ese buffer se queda corto se REDIMENSIONA a media lista, lo
     * que deja a las areas ya despachadas apuntando al buffer viejo. Aqui, si no cabe, se cuenta y se
     * omite el cull de esa area: el frame sigue saliendo correcto porque los comandos no se tocan.</p>
     */
    private static StorageBuffer bufferForCurrentFrame() {
        int frames = Renderer.getFramesNum();

        if (aabbBuffers == null || aabbBuffers.length != frames) {
            if (aabbBuffers != null) {
                for (StorageBuffer buffer : aabbBuffers) {
                    buffer.freeBuffer();
                }
            }

            aabbBuffers = new StorageBuffer[frames];

            for (int i = 0; i < frames; i++) {
                aabbBuffers[i] = new StorageBuffer(AABB_BYTES_PER_FRAME, MemoryTypes.HOST_MEM);
            }

            lastFrame = -1;
        }

        int frame = Renderer.getCurrentFrame();

        if (frame != lastFrame) {
            aabbBuffers[frame].reset();
            lastFrame = frame;
        }

        return aabbBuffers[frame];
    }

    /**
     * Escribe la caja de una seccion (8 floats) en el buffer del frame.
     *
     * <p>Toma COORDENADAS y no un {@code RenderSection} a proposito: en este paquete hay otro
     * {@code RenderSection} (el del mesher de Organellium) que ensombrece al de VulkanMod, y un
     * import ambiguo aqui compila o no segun el dia. Con enteros no hay nada que confundir. (o_o)</p>
     */
    public static void writeAabb(ByteBuffer target, int xOffset, int yOffset, int zOffset,
                                 float camX, float camY, float camZ) {
        float minX = xOffset - camX - AABB_INFLATE;
        float minY = yOffset - camY - AABB_INFLATE;
        float minZ = zOffset - camZ - AABB_INFLATE;
        float maxX = xOffset + 16 - camX + AABB_INFLATE;
        float maxY = yOffset + 16 - camY + AABB_INFLATE;
        float maxZ = zOffset + 16 - camZ + AABB_INFLATE;

        LodCulling.writeAabb(target, minX, minY, minZ, maxX, maxY, maxZ);

        commands++;

        if (ENABLED && !frustumVisible(minX, minY, minZ, maxX, maxY, maxZ)) {
            shadowCulled++;
        }

        // Linea periodica: el numero tiene que salir en el log del brazo, no deducirse. (o_o)
        if (ENABLED && commands % 4096 == 0) {
            Initializer.LOGGER.info("[table-cull] {}", describe());
        }
    }

    /**
     * Los 6 planos del frustum a partir de la vista-proyeccion, con la MISMA convencion que
     * {@code lod_cull.csh} (Gribb-Hartmann sobre las FILAS de la matriz). Copiada del shader a
     * proposito: si se escribe "la version de libro" y no coincide con la del kernel, el numero no
     * compara nada. (o_o)
     */
    private static void extractPlanes(Matrix4f m) {
        float[] p = PLANES;

        // Fila i de una mat4 de JOML = (m0i, m1i, m2i, m3i).
        float r0x = m.m00(), r0y = m.m10(), r0z = m.m20(), r0w = m.m30();
        float r1x = m.m01(), r1y = m.m11(), r1z = m.m21(), r1w = m.m31();
        float r2x = m.m02(), r2y = m.m12(), r2z = m.m22(), r2w = m.m32();
        float r3x = m.m03(), r3y = m.m13(), r3z = m.m23(), r3w = m.m33();

        // (r3 + r0, r3 - r0, r3 + r1, r3 - r1, r2, r3 - r2), igual que el kernel. (o_o)
        setPlane(0, r3x + r0x, r3y + r0y, r3z + r0z, r3w + r0w);
        setPlane(1, r3x - r0x, r3y - r0y, r3z - r0z, r3w - r0w);
        setPlane(2, r3x + r1x, r3y + r1y, r3z + r1z, r3w + r1w);
        setPlane(3, r3x - r1x, r3y - r1y, r3z - r1z, r3w - r1w);
        setPlane(4, r2x, r2y, r2z, r2w);
        setPlane(5, r3x - r2x, r3y - r2y, r3z - r2z, r3w - r2w);
    }

    private static void setPlane(int index, float x, float y, float z, float w) {
        int base = index * 4;

        PLANES[base] = x;
        PLANES[base + 1] = y;
        PLANES[base + 2] = z;
        PLANES[base + 3] = w;
    }

    /** mismo test que {@code frustumVisible} del shader. (o_o) */
    private static boolean frustumVisible(float minX, float minY, float minZ,
                                          float maxX, float maxY, float maxZ) {
        extractPlanes(VIEW_PROJ);

        for (int i = 0; i < 6; i++) {
            int base = i * 4;
            float px = PLANES[base];
            float py = PLANES[base + 1];
            float pz = PLANES[base + 2];
            float pw = PLANES[base + 3];

            float sx = px > 0.0f ? maxX : minX;
            float sy = py > 0.0f ? maxY : minY;
            float sz = pz > 0.0f ? maxZ : minZ;

            if (px * sx + py * sy + pz * sz + pw < 0.0f) {
                return false;
            }
        }

        return true;
    }

    /**
     * Sube las cajas del frame y devuelve su offset, o {@code -1} si no cupieron (no se redimensiona a
     * media lista: las areas ya despachadas apuntan al buffer actual). (o_o)
     */
    public static long upload(ByteBuffer aabbs) {
        StorageBuffer buffer = bufferForCurrentFrame();
        int bytes = aabbs.remaining();

        if (buffer.getUsedBytes() + bytes > buffer.getBufferSize()) {
            overflows++;

            return -1L;
        }

        buffer.recordCopyCmd(aabbs);

        return buffer.getOffset();
    }

    /**
     * Lanza el cull sobre los comandos ya subidos. Devuelve false si no se pudo: en ese caso los
     * comandos quedan COMO ESTABAN y el draw de despues es el de siempre, asi que el fallo es inocuo.
     * (o_o)
     */
    public static boolean dispatch(VkCommandBuffer commandBuffer, long aabbOffset,
                                   IndirectBuffer indirectBuffer, long indirectOffset, int drawCount) {
        if (!ENABLED || drawCount <= 0 || aabbOffset < 0) {
            return false;
        }

        try {
            // flags = 0: SOLO frustum. El Hi-Z no se usa aqui porque la CPU ya descarto lo ocluido y
            // encenderlo taparia un fallo de indices con un "es que estaba detras". (o_o)
            // [DELTA] (2026-10-31) -1 = esta pasada NO pide cobertura medida (la tabla de dibujo no
            // decide niveles del LOD; la medida es del camino del LOD). (o_-)
            boolean ok = LodCulling.prepare(commandBuffer, bufferForCurrentFrame(), aabbOffset,
                    indirectBuffer, indirectOffset, drawCount, VIEW_PROJ, 0, -1);

            if (ok) {
                dispatches++;

                // [DELTA] (2026-10-29) L9: un flag que no aparece en el log del brazo no existe para
                // el A/B. Esta linea es la que distingue 'el cull corrio' de 'la bandera no llego'.
                if (!loggedFirst) {
                    loggedFirst = true;
                    Initializer.LOGGER.info(
                            "[table-cull] primer dispatch: {} comandos, camara=({}, {}, {}) frustum-solo",
                            drawCount, cameraX(), cameraY(), cameraZ());
                }
            } else {
                failures++;
            }

            return ok;
        } catch (Throwable t) {
            failures++;
            Initializer.LOGGER.error("[table-cull] el dispatch fallo; el frame se dibuja sin cull", t);

            return false;
        }
    }

    /** Camara del shader, en floats. La MISMA que alimenta {@code CameraWorldPos}. (o_o) */
    public static long cameraAddress() {
        return VRenderSystem.getCapturedCameraPos().ptr;
    }

    public static float cameraX() {
        return MemoryUtil.memGetFloat(cameraAddress());
    }

    public static float cameraY() {
        return MemoryUtil.memGetFloat(cameraAddress() + 4);
    }

    public static float cameraZ() {
        return MemoryUtil.memGetFloat(cameraAddress() + 8);
    }

    /**
     * La vista-proyeccion del frame. La llama quien va a escribir cajas, ANTES de escribirlas: la
     * sombra en CPU necesita la matriz ya cargada. (o_o)
     */
    public static void captureViewProj() {
        FloatBuffer mvp = VRenderSystem.getMVP().buffer.asFloatBuffer();
        mvp.position(0);
        VIEW_PROJ.set(mvp);
    }

    public static int commands() {
        return commands;
    }

    public static int shadowCulled() {
        return shadowCulled;
    }

    public static int dispatches() {
        return dispatches;
    }

    public static int overflows() {
        return overflows;
    }

    public static int failures() {
        return failures;
    }

    public static String describe() {
        return String.format("comandos=%d sombraApagaria=%d dispatches=%d desbordes=%d fallos=%d",
                commands, shadowCulled, dispatches, overflows, failures);
    }

    private static boolean bool(String key, boolean defaultValue) {
        String value = System.getProperty(key);

        return value == null ? defaultValue : Boolean.parseBoolean(value);
    }
}
