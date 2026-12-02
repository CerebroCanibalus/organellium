// [DELTA] P8 (2026-10-21): LAS ENTIDADES PARA LA SOMBRA DE LAS ENTIDADES (el compute
// `basic/field_shadow/field_shadow`).
//
// QUE ES: la lista de entidades (posicion + FORMA) que el compute de la sombra lee para proyectar sus
// siluetas sobre el terreno.
//
// LA FORMA: NO es la hitbox, es la del MODELO (el General lo pidió el 2026-10-21: "no todos los mobs
// tienen la misma forma, deberiamos detectar la forma del modelo"). Un zombie (cuerpo, cabeza, 2
// brazos, 2 piernas), un creeper (4 patas) y un slime (una esfera) tienen siluetas MUY distintas, y
// una caja unica las iguala todas => la sombra "solo oscurece bloques" y no se lee como un mob.
//
// COMO SE SACA LA FORMA (todo del lado del cliente, sin reflection):
//   1. `Minecraft.getEntityRenderDispatcher().getRenderer(ent)` => el renderer de esa entidad.
//   2. `LivingEntityRenderer.getModel()` => el `HierarchicalModel` => `root()` => el `ModelPart` raiz.
//   3. `ModelPart.visit(PoseStack, Visitor)` => recorre el ARBOL del modelo y da la POSE de cada
//      `ModelPart.Cube` (la API PUBLICA de vanilla para esto: no hay que tocar los campos privados).
//   4. Las 8 esquinas de cada cube se transforman por esa pose => el AABB de la parte en el mundo.
//
// LA CADENA DE TRANSFORMACIONES (copiada del render del cuerpo, `LivingEntityRenderer.render`):
//   `scale(180 - bodyYaw)` -> `scale(-1,-1,1)` -> (el `scale` propio del mob y el `translate` NO se
//   copian: son especificos de cada mob y solo desplazan un poco la silueta).
//   OJO: el `scale(-1,-1,1)` espeja el modelo (el Y del modelo va hacia ABAJO) => las cajas salen
//   con el Y hacia arriba, como en el mundo. Y el yaw: el render usa `180 - bodyYaw` con el espejo
//   en X => para una silueta (casi) simetrica en X, eso equivale a `rot(-bodyYaw)` => es lo que se
//   pasa al compute.
//
// EL CACHE POR TIPO: el modelo es el MISMO para todos los zombies => la forma se calcula UNA vez por
// tipo y se cachea => el coste por frame es CERO de CPU (solo la rotacion por entidad, que la hace
// el compute en la GPU).
//
// EL TRABAJO DE CPU ES UNA COPIA (nada mas): se recorren las entidades que se van a dibujar, se
// filtran las que pueden tener sombra y se escriben sus cajas. El General lo dijo claro
// (2026-10-21): "la CPU ya se la lleva mayormente worldgen, la luz es para GPU en su gran mayoria"
// => aqui NO hay DDA, NO hay busqueda de emisores y NO hay matematicas de luz: solo un memcpy.
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.HierarchicalModel;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.ListModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.AABB;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * [DELTA] P8 (2026-10-21): la lista de entidades para la sombra de las entidades.
 *
 * <p><b>El formato del SSBO</b> (un solo buffer, dos zonas):
 * <ul>
 *   <li>las CABECERAS: 8 uints por entidad, en los primeros {@code MAX * 8} uints:
 *     <ul><li>[0..2] = la posicion en bloques de MUNDO (enteros)</li>
 *     <li>[3] = flags (bit 0 = tiene cajas)</li>
 *     <li>[4] = cuantas cajas tiene</li>
 *     <li>[5] = el yaw del CUERPO en centesimas de grado (con signo) => el compute rota las cajas</li>
 *     <li>[6..7] = relleno</li></ul></li>
 *   <li>las CAJAS: 6 uints por caja (centro x,y,z en 1/16 de bloque con signo + semi x,y,z en 1/16),
 *     a partir de {@code MAX * 8}. La caja {@code c} de la entidad {@code n} esta en
 *     {@code MAX * 8 + n * MAX_CAJAS * 6 + c * 6}.</li>
 * </ul>
 * </p>
 */
public final class EntityShadowSources {

    private static final org.apache.logging.log4j.Logger LOGGER =
            org.apache.logging.log4j.LogManager.getLogger("Organellium");

    /** Cuantas entidades caben (las mas cercanas; el resto no tiene luz cerca). */
    public static final int MAX = 128;

    /** Cuantas cajas (partes del modelo) se publican por entidad. */
    public static final int MAX_CAJAS = 12;

    /** 8 uints por entidad (la cabecera). */
    public static final int HEADER_UINTS = 8;

    /** 6 uints por caja. */
    public static final int CUBE_UINTS = 6;

    /** De grados a radianes. */
    private static final float DEG2RAD = (float) (Math.PI / 180.0);

    /** La posicion de la ULTIMA entidad publicada (para la telemetria: donde esta el mob). */
    private static volatile int lastX;
    private static volatile int lastY;
    private static volatile int lastZ;

    /** La posicion de la ultima entidad publicada (la telemetria del log). */
    public static String lastPos() {
        return lastX + "," + lastY + "," + lastZ;
    }

    // [DELTA] LUMINA PERF (2026-12-02): LA ZONA 3 del buffer (la lista de tiles a borrar). Va ANTES de
    // `BYTES` porque `BYTES` la cuenta, y Java no deja referenciar hacia adelante. (o_-)
    public static final int SLOT_ZONE_BASE = MAX * HEADER_UINTS + MAX * MAX_CAJAS * CUBE_UINTS;
    public static final int SLOT_ZONE_UINTS = 4096;

    public static final int BYTES =
            (SLOT_ZONE_BASE + SLOT_ZONE_UINTS) * Integer.BYTES;

    // ================================================================================================
    // [DELTA] LUMINA PERF (2026-12-02) **LA LISTA DE TROZOS DE ATLAS QUE HAY QUE BORRAR.**
    //
    // MEDIDO: el pase de sombra borraba el atlas ENTERO en cada frame (5.760 x 5.760 = 33 MB con el
    // cubo por defecto) para despues proyectar CINCO siluetas. Ese borrado es el grueso del tramo
    // `fuentes` (2,5-3,4 ms de tarjeta). Lo que hay que borrar es solo lo que se escribio el frame
    // anterior, y eso lo sabe la CPU: cada entidad escribe en el tile de SU seccion y en el de sus 26
    // vecinas (la sombra cae a menos de `range` bloques, o sea como mucho una seccion de distancia).
    //
    // LA UNION CON EL FRAME ANTERIOR NO ES OPCIONAL: si un mob se va de la caja y solo se borrara lo
    // de este frame, su sombra se quedaria pintada PARA SIEMPRE. Por eso se limpian las dos listas.
    //
    // La lista va en la MISMA zona del buffer de entidades (zona 3), asi NO hay que anadir un recurso
    // al pipeline: anadir uno exige tocar la tabla de Java y el shader a la vez, y si no cuadra el
    // pase queda muerto toda la sesion (landmine 224). Si no cabe (muchisimas entidades), se manda -1
    // y el pase hace el barrido completo de antes: nunca se queda una sombra sin borrar. (x_x)
    // ================================================================================================

    private static final int[] POS = new int[MAX * 3];
    private static final int[] SLOTS_AHORA = new int[SLOT_ZONE_UINTS];
    private static final int[] SLOTS_ANTES = new int[SLOT_ZONE_UINTS];
    private static final long[] SLOT_STAMP = new long[VoxelOccupancyBuffer.SLOTS];
    private static long stampSlots;
    private static int nSlotsAntes;
    private static int lastSlotCount;

    /** Cuantos tiles hay que borrar: 0 = ninguno, <0 = no cabe la lista (barrido completo). (o_-) */
    public static int slotCount() {
        return lastSlotCount;
    }

    /**
     * Las secciones de las entidades de este frame (con sus 26 vecinas) MAS las del frame anterior,
     * en slots del anillo. Escribe la lista en la zona 3 del staging. (o_-)
     */
    private static void construirListaDeTiles(int nEntidades) {
        stampSlots++;
        int total = 0;
        boolean noCabe = false;
        for (int i = 0; i < nEntidades; i++) {
            int sx = Math.floorDiv(POS[i * 3], 16);
            int sy = Math.floorDiv(POS[i * 3 + 1], 16);
            int sz = Math.floorDiv(POS[i * 3 + 2], 16);
            // El halo sale del ALCANCE real (`halo()`, el mismo que usa el horneado): con el default
            // son 15 bloques = 1 seccion; con un alcance mayor la sombra llega mas lejos y hay que
            // borrar mas. Cablear 1 aqui seria el tipico "numero que vive en dos sitios" (landmine
            // 175) y la sombra quedaria pintada donde nadie la borra. (x_x)
            int h = Math.max(1, Math.min(4, OrganelliumField.halo()));
            for (int dy = -h; dy <= h; dy++) {
                for (int dz = -h; dz <= h; dz++) {
                    for (int dx = -h; dx <= h; dx++) {
                        int slot = VoxelOccupancyBuffer.ringSlot(sx + dx, sy + dy, sz + dz);
                        if (slot < 0 || slot >= VoxelOccupancyBuffer.SLOTS) {
                            continue;
                        }
                        if (SLOT_STAMP[slot] == stampSlots) {
                            continue;
                        }
                        SLOT_STAMP[slot] = stampSlots;
                        if (total >= SLOT_ZONE_UINTS) {
                            noCabe = true;
                            continue;
                        }
                        SLOTS_AHORA[total++] = slot;
                    }
                }
            }
        }
        for (int i = 0; i < nSlotsAntes; i++) {
            int slot = SLOTS_ANTES[i];
            if (slot < 0 || slot >= VoxelOccupancyBuffer.SLOTS || SLOT_STAMP[slot] == stampSlots) {
                continue;
            }
            SLOT_STAMP[slot] = stampSlots;
            if (total >= SLOT_ZONE_UINTS) {
                noCabe = true;
                continue;
            }
            SLOTS_AHORA[total++] = slot;
        }
        if (noCabe) {
            lastSlotCount = -1;
            nSlotsAntes = 0;
            return;
        }
        for (int i = 0; i < total; i++) {
            STAGING_I.put(SLOT_ZONE_BASE + i, SLOTS_AHORA[i]);
        }
        System.arraycopy(SLOTS_AHORA, 0, SLOTS_ANTES, 0, total);
        nSlotsAntes = total;
        lastSlotCount = total;
    }

    /**
     * [DELTA] P8-ter (2026-10-21): EL FLAG DE LA SOMBRA DE ENTIDADES (default OFF: es un A/B, lo
     * decide el General con sus ojos).
     *
     * <p>[DELTA] LUMINA (2026-10-21): ahora lo decide el USUARIO
     * ({@code organellium.lumina.entityShadows}, o la clave vieja
     * {@code organellium.light.entityShadow}) =&gt; {@link team.visceral.organellium.glue.config.LuminaConfig}
     * lo lee con el -D explicito por delante, luego el archivo del jugador
     * ({@code config/organellium-light.properties}), luego el default.</p>
     */
    public static final boolean ENABLED =
            team.visceral.organellium.glue.config.LuminaConfig.entityShadowsEnabled();

    /**
     * [DELTA] P8-ter (2026-10-21): la atenuacion de la sombra (0 = sin sombra; 1 = sombra total).
     * Tambien por las dos fuentes (-D, luego el archivo del jugador).
     */
    public static final float STRENGTH = shadowStrength();

    private static float shadowStrength() {
        String v = team.visceral.organellium.glue.config.OrganelliumFlags
                .get("organellium.light.entityShadow.strength");
        if (v == null) {
            return 0.65f;
        }
        try {
            return Float.parseFloat(v.trim());
        } catch (NumberFormatException e) {
            return 0.65f;
        }
    }

    /**
     * [DELTA] P8 (2026-10-21): CUANTO ATENUA la sombra (0 = nada; 1 = sombra total). Default 0.65: una
     * sombra de entidad no es un bloque opaco (un mob es de flesh y se ve la luz a.traves), asi que
     * atenua en vez de cortar.
     *
     * <p>[DELTA] P8-ter (2026-10-21): el valor sale de {@link #STRENGTH} (las dos fuentes: -D y el
     * archivo del jugador).</p>
     */

    /** A partir de esta distancia (en bloques) la entidad no se publica (no hay luz que la proyecte). */
    private static final int MAX_DIST = 64;

    private static StorageBuffer buffer;

    private static final ByteBuffer STAGING =
            ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer STAGING_I = STAGING.asIntBuffer();

    /** Cuantas entidades se publicaron en el ultimo frame (telemetria). */
    private static int lastCount;

    /** Cuantas cajas se publicaron en el ultimo frame (telemetria). */
    private static int lastCubes;

    /**
     * [DELTA] P8 (2026-10-21): LA FORMA POR TIPO (la cache). El modelo es el mismo para todos los
     * zombies => la forma se calcula una vez y se reusa (el coste por frame de CPU es CERO).
     *
     * <p>Cada caja: {centroX, centroY, centroZ, semiX, semiY, semiZ} en 1/16 de bloque, en el espacio
     * local de la entidad (el yaw NO aplicado: lo aplica el compute).</p>
     */
    private static final Map<EntityType<?>, float[][]> SHAPES = new HashMap<>();

    /** El "no hay forma" cacheado (un array vacio): con `null` el cache NO funcionaba y la forma se
     *  recalculaba cada frame (el log se repetia sin parar). */
    private static final float[][] SIN_FORMA = new float[0][];

    private EntityShadowSources() {
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
        }
        return buffer;
    }

    /** Cuantas entidades se publicaron en el ultimo frame. */
    public static int count() {
        return lastCount;
    }

    /** Cuantas cajas se publicaron en el ultimo frame. */
    public static int cubes() {
        return lastCubes;
    }

    /**
     * La FORMA de un tipo de entidad: las cajas de su MODELO, en 1/16 de bloque y en el espacio local.
     *
     * <p>Se cachea por tipo (el modelo es el mismo para todos los de un tipo) => el coste por frame
     * es cero. Si el modelo no se puede leer (un mob con un renderer raro), se devuelve {@code null} y
     * la entidad no proyecta sombra (se lo dice el log, una vez por tipo).</p>
     */
    private static float[][] shapeOf(Entity e) {
        EntityType<?> type = e.getType();
        float[][] cached = SHAPES.get(type);
        if (cached != null) {
            return cached.length == 0 ? null : cached;
        }
        float[][] shape = computeShape(e);
        // [DELTA] P8 (2026-10-21): OJO, el "sin forma" se cachea como un array VACIO (no `null`):
        // con `null` el `get` devolvia `null` siempre => la forma se recalculaba CADA FRAME (y el log
        // se repitia sin parar => el LAG).
        SHAPES.put(type, shape == null ? SIN_FORMA : shape);
        if (shape == null || shape.length == 0) {
            LOGGER.info("[EntityShadow] {}: SIN forma (ni modelo ni hitbox) => no proyecta sombra", type);
        } else if (shape.length == 1 && shape[0][3] > 0.6F) {
            // Una sola caja "grande" = la HITBOX (el modelo no dio cajas).
            LOGGER.info("[EntityShadow] {}: el modelo no dio cajas => se usa la HITBOX", type);
        }
        return (shape == null || shape.length == 0) ? null : shape;
    }

    /** La forma, calculada del MODELO (el cache la llama una vez por tipo). */
    private static float[][] computeShape(Entity e) {
        try {
            EntityRenderer<?> renderer =
                    Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(e);
            if (!(renderer instanceof LivingEntityRenderer<?, ?> living)) {
                return hitboxShape(e);
            }
            EntityModel<?> model = living.getModel();
            // [DELTA] P8 (2026-10-21): LAS PARTES DEL MODELO. En 1.21.1 hay DOS estilos:
            //   - `ListModel` (el nuevo): las partes son SUELTAS y `parts()` es publico.
            //   - `HierarchicalModel` (el viejo): las partes cuelgan de un arbol y `root()` da la raiz.
            // (Por eso el jugador/zombie/pig NO tenían cajas y el bat/squid si: son estilos distintos.)
            List<ModelPart> partes = new ArrayList<>();
            if (model instanceof ListModel<?> list) {
                for (ModelPart p : list.parts()) {
                    partes.add(p);
                }
            } else if (model instanceof HumanoidModel<?> hum) {
                // [DELTA] P8 (2026-10-21): LOS HUMANOIDES (zombie, aldeano, esqueleto, el JUGADOR).
                // En 1.21.1 el `HumanoidModel` NO extiende `ListModel`: es un `AgeableListModel` (cuyas
                // listas `headParts()`/`bodyParts()` son PROTECTED => no se pueden leer). Pero sus
                // 7 partes son PUBLICAS => se leen directamente. Sin esta rama el zombie caia al
                // respaldo de la hitbox (medido el 2026-10-21) => su sombra era un poste, no su
                // silueta.
                partes.add(hum.head);
                partes.add(hum.hat);
                partes.add(hum.body);
                partes.add(hum.rightArm);
                partes.add(hum.leftArm);
                partes.add(hum.rightLeg);
                partes.add(hum.leftLeg);
            } else if (model instanceof HierarchicalModel<?> hier) {
                partes.add(hier.root());
            }
            if (partes.isEmpty()) {
                // Un modelo raro (o de un mod): la HITBOX (que siempre existe) => al menos la
                // silueta del volumen del mob.
                LOGGER.info("[EntityShadow] {}: el modelo ({}) no es ni ListModel ni "
                        + "HierarchicalModel => se usa la HITBOX", e.getType(),
                        model.getClass().getSimpleName());
                return hitboxShape(e);
            }
            // LA CADENA DEL RENDER (copiada de `LivingEntityRenderer.render`), SIN LA ROTACION:
            //   `scale(-1,-1,1)` (el espejo: el Y del modelo va hacia ABAJO) y `translate(0,-1.501,0)`.
            //   La ROTACION se aplica DESPUES, por entidad (ver `rotar`), porque depende del yaw del
            //   CUERPO, que cambia en cada frame => no se puede cachear por tipo.
            //
            // [DELTA] P8-bis (2026-10-21): LA CADENA DEL RENDER. La de `LivingEntityRenderer.render`
            // es: `rot(yaw del cuerpo)` (lo pone `setupRotations`) -> `scale(-1,-1,1)` (el espejo)
            // -> `translate(0,-1.501,0)` -> el modelo. El yaw es el TRANSFORM EXTERNO => se aplica al
            // final, alrededor de la entidad.
            //
            // POR QUE LA CACHE NO LLEVA EL YAW: el yaw del CUERPO cambia en cada frame => no se
            // puede cachear por tipo. Pero el espejo y el translate SI son fijos => la cache guarda
            // las cajas YA en ese espacio y por entidad solo se aplica el yaw (alrededor de la
            // entidad, que es su pivote).
            //
            // [DELTA] P8 (2026-10-21): EL BUG DE LA "CAJA VOLTEADA" (lo|reporto el General): el yaw
            // se aplicaba con el signo equivocado (`-bodyYaw` en vez de `180 - bodyYaw`, que es lo
            // que hace el render) => la silueta salia girada 180 grados de mas.
            PoseStack pose = new PoseStack();
            pose.scale(-1.0F, -1.0F, 1.0F);
            pose.translate(0.0F, -1.501F, 0.0F);

            List<float[]> out = new ArrayList<>();
            final int[] partesVistas = {0};
            Matrix4f mat = new Matrix4f();
            Vector4f v = new Vector4f();
            ModelPart.Visitor visitor = (p, path, index, cube) -> {
                partesVistas[0]++;
                if (out.size() >= MAX_CAJAS) {
                    return;
                }
                p.pose().get(mat);
                float loX = Float.MAX_VALUE;
                float loY = Float.MAX_VALUE;
                float loZ = Float.MAX_VALUE;
                float hiX = -Float.MAX_VALUE;
                float hiY = -Float.MAX_VALUE;
                float hiZ = -Float.MAX_VALUE;
                for (int c = 0; c < 8; c++) {
                    float x = (c & 1) == 0 ? cube.minX : cube.maxX;
                    float y = (c & 2) == 0 ? cube.minY : cube.maxY;
                    float z = (c & 4) == 0 ? cube.minZ : cube.maxZ;
                    v.set(x, y, z, 1.0F);
                    mat.transform(v);
                    loX = Math.min(loX, v.x());
                    loY = Math.min(loY, v.y());
                    loZ = Math.min(loZ, v.z());
                    hiX = Math.max(hiX, v.x());
                    hiY = Math.max(hiY, v.y());
                    hiZ = Math.max(hiZ, v.z());
                }
                // El centro y la semi-extension, en 1/16 de bloque (las unidades del modelo).
                out.add(new float[]{
                        (loX + hiX) * 0.5F, (loY + hiY) * 0.5F, (loZ + hiZ) * 0.5F,
                        (hiX - loX) * 0.5F, (hiY - loY) * 0.5F, (hiZ - loZ) * 0.5F});
            };
            // Cada parte se dibuja con la pose del MODELO + la suya (`ListModel.renderToBuffer`
            // hace justo eso: `part.render(poseStack, ...)`).
            for (ModelPart part : partes) {
                part.visit(pose, visitor);
            }
            if (out.isEmpty()) {
                return hitboxShape(e);
            }
            LOGGER.info("[EntityShadow] modelo de {}: {} parte(s) con cajas => {} caja(s) para la sombra"
                            + " (renderer={}, modelo={})", e.getType(), partesVistas[0], out.size(),
                    renderer.getClass().getSimpleName(), model.getClass().getSimpleName());
            return out.toArray(new float[0][]);
        } catch (Throwable t) {
            LOGGER.warn("[EntityShadow] no se pudo leer el modelo de " + e.getType() + ": "
                    + t.getMessage());
            return hitboxShape(e);
        }
    }

    /**
     * La HITBOX de la entidad (el volumen que ocupa): siempre existe => es el respaldo cuando el
     * modelo no se puede leer. En 1/16 de bloque y en el espacio local (los pies en el origen).
     */
    private static float[][] hitboxShape(Entity e) {
        AABB bb = e.getBoundingBox();
        double sx = (bb.maxX - bb.minX) * 0.5;
        double sy = (bb.maxY - bb.minY) * 0.5;
        double sz = (bb.maxZ - bb.minZ) * 0.5;
        if (sx <= 0.0 || sy <= 0.0 || sz <= 0.0) {
            return null;
        }
        // El centro de la caja, RELATIVO a los pies de la entidad (el Y del mundo).
        return new float[][]{{0.0F, (float) sy, 0.0F, (float) sx, (float) sy, (float) sz}};
    }

    /**
     * Llena el staging con las entidades de este frame y lo sube a la GPU.
     *
     * @param camX la posicion de la camara (para el filtro de distancia).
     */
    public static void upload(VkCommandBuffer cb, double camX, double camY, double camZ) {
        STAGING_I.clear();
        int n = 0;
        int cubes = 0;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null) {
            for (Entity e : mc.level.entitiesForRendering()) {
                if (n >= MAX) {
                    break;
                }
                if (!(e instanceof LivingEntity)) {
                    continue;                   // solo los mobs y el jugador (los items no proyectan)
                }
                // [DELTA] P8 (2026-10-21): OJO, el filtro de espectador QUITADO. Con el, el propio
                // jugador (que en espectador es `isSpectator() == true`) se descartaba => la lista
                // quedaba vacia => el compute de sombra no corria NUNCA => "no se ve ninguna sombra"
                // (medido el 2026-10-21: `sombraRuns=1 entidadesSombra=1` y nada mas).
                double dx = e.getX() - camX;
                double dy = e.getY() - camY;
                double dz = e.getZ() - camZ;
                if (dx * dx + dy * dy + dz * dz > (double) MAX_DIST * MAX_DIST) {
                    continue;                   // lejos: no hay luz que la alcance
                }
                float[][] shape = shapeOf(e);
                if (shape == null || shape.length == 0) {
                    continue;                   // sin forma (o un modelo sin cajas)
                }
                int base = n * HEADER_UINTS;
                float ex = (float) Math.floor(e.getX());
                float ey = (float) Math.floor(e.getY());
                float ez = (float) Math.floor(e.getZ());
                STAGING_I.put(base, (int) ex);
                STAGING_I.put(base + 1, (int) ey);
                STAGING_I.put(base + 2, (int) ez);
                lastX = (int) ex;
                lastY = (int) ey;
                lastZ = (int) ez;
                POS[n * 3] = (int) ex;
                POS[n * 3 + 1] = (int) ey;
                POS[n * 3 + 2] = (int) ez;
                STAGING_I.put(base + 3, 1);      // flags: tiene cajas
                STAGING_I.put(base + 4, shape.length);
                // El yaw del CUERPO. OJO: las cajas YA van rotadas (abajo), asi que aqui solo se
                // deja el valor por si hace falta (el compute no lo usa: las cajas estan en el mundo).
                float bodyYaw = e instanceof LivingEntity le ? le.yBodyRot : e.getYRot();
                STAGING_I.put(base + 5, (int) Math.round(bodyYaw * 100.0F));
                STAGING_I.put(base + 6, 0);
                STAGING_I.put(base + 7, 0);
                // [DELTA] P8-bis (2026-10-21): EL YAW, Y SOLO EL YAW.
                //
                // La cache por tipo ya tiene el ESPEJO y el TRANSLATE del render aplicados (la pose
                // de arriba) => las cajas estan en el espacio "post-mirror, post-translate", relativo
                // a la entidad. El yaw del render es el transform EXTERNO (`setupRotations` va antes
                // que todo) => se aplica AL FINAL, alrededor de la entidad (su pivote).
                //
                // EL SIGNO: el render usa `Axis.YP.rotationDegrees(180 - bodyYaw)`; en la convencion
                // del render (`x' = x*cos + z*sin`, `z' = -x*sin + z*cos`) eso es el angulo
                // `180 - bodyYaw`. Antes se usaba `-bodyYaw` => la silueta salia girada 180 grados
                // de mas (el "caja volteada" del General).
                float yaw = (180.0F - bodyYaw) * DEG2RAD;
                float cs = (float) Math.cos(yaw);
                float sn = (float) Math.sin(yaw);
                int cubeBase = MAX * HEADER_UINTS + n * MAX_CAJAS * CUBE_UINTS;
                for (int c = 0; c < shape.length && c < MAX_CAJAS; c++) {
                    float[] box = shape[c];
                    // El centro RELATIVO a la entidad (el yaw se aplica alrededor de ella).
                    float cx = box[0] - ex;
                    float cz = box[2] - ez;
                    // La rotacion (la convencion del render: `x' = x*cos + z*sin`).
                    float rx = cx * cs + cz * sn;
                    float rz = -cx * sn + cz * cs;
                    int cubeIdx = cubeBase + c * CUBE_UINTS;
                    STAGING_I.put(cubeIdx, (int) Math.round((rx + ex) * 16.0F));
                    STAGING_I.put(cubeIdx + 1, (int) Math.round((box[1] + ey) * 16.0F));
                    STAGING_I.put(cubeIdx + 2, (int) Math.round((rz + ez) * 16.0F));
                    // La semi-extension NO se rota (es una aproximacion de la silueta).
                    STAGING_I.put(cubeIdx + 3, (int) Math.round(box[3] * 16.0F));
                    STAGING_I.put(cubeIdx + 4, (int) Math.round(box[4] * 16.0F));
                    STAGING_I.put(cubeIdx + 5, (int) Math.round(box[5] * 16.0F));
                    cubes++;
                }
                n++;
            }
        }
        lastCount = n;
        lastCubes = cubes;
        construirListaDeTiles(n);
        STAGING.position(0).limit(BYTES);
        buffer().reset();
        buffer().recordCopyCmd(STAGING);
    }
}
