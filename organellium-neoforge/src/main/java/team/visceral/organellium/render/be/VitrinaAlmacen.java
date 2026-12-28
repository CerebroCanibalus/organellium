// [DELTA] VITRINA CACHE (2026-12-19) - Module: neoforge
//
// EL ALMACEN DE LA VITRINA: los cofres CERRADOS se dibujan UNA VEZ y su geometria vive en un
// VertexBuffer persistente por seccion. Cada frame solo se dibuja ese buffer (cero generacion de
// vertices en CPU, cero transformaciones de ModelPart, cero copias de 40 MB). (o_-)
//
// POR QUE EXISTE: con 17k cofres el bucle de block entities emitia ~1.2M de vertices CADA FRAME
// por el camino de `ChestRenderer` -> `ModelPart.Cube` -> `BufferBuilder` (transformado por
// PoseStack y atlas sprite, mas el flush de un buffer gigante). Eso es CPU pura y explica los
// 16-30 fps medidos con el campo de cofres. La idea es la misma que la de "block entities
// optimizadas" (sin codigo ni marca): si el BE no cambia, su malla se reutiliza. (o_-)
//
// QUE SE CACHEA (lista blanca ESTRECHA): `ChestRenderer` EXACTO (cofres, cofres trampa y cofre
// del End) cuando el cofre esta CERRADO (`getOpenNess(0)==0 y (1)==0` en el y en su vecino si es
// doble, y `chestLidController` no tiene apertura pendiente porque openness se revisa en ambos
// extremos de la interpolacion) y `BedRenderer` EXACTO (camas: malla estatica, color y mitades
// entran en la firma). El resto de BE (signos, shulkers, portales, spawners, mods) sigue el
// camino de siempre, sin cambios. (o_-)
//
// COMO SE INVALIDA: por seccion compilada (objeto `CompiledSection` nuevo = reconstruir), por
// estado del bloque, por identidad del renderer (recarga de recursos), por luz empacada propia
// y del vecino (combina igual que `BrightnessCombiner`), por apertura (un cofre que se abre sale
// del cache y se dibuja vivo; al cerrarse vuelve a entrar) y por `destructionProgress` (crack de
// rotura -> vivo). (o_-)
//
// COMO SE DIBUJA: por RenderType y UNA vez por seccion visible; las coordenadas cacheadas son
// relativas al origen de la seccion (`xOffset/yOffset/zOffset`) y la traslacion a camara se mete
// en la pila de `ModelViewMat` (una por seccion). El pipeline se ata una vez por RenderType y se
// reusa para todas las secciones de ese tipo. `Drawer.drawCached` usa el index buffer de quads
// del motor (sin copiar vertices). (o_-)
//
// KILL-SWITCH: `organellium.render.be.cache=false` -> camino viejo exacto. Cualquier fallo de
// captura o dibujo cae a vivo para esa seccion / para todas y se registra en el log; nunca
// revienta el cliente. (o_-)
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.be;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BedRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.world.level.block.AbstractChestBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BedBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.LidBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.AABB;
import net.vulkanmod.interfaces.ShaderMixed;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.build.task.CompiledSection;
import net.vulkanmod.render.chunk.frustum.VFrustum;
import net.vulkanmod.render.pipeline.RenderStateSnapshot;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.VertexBuffer;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.util.MappedBuffer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4fStack;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;

/**
 * [DELTA] VITRINA CACHE (2026-12-19) El cache de mallas estaticas de cofres cerrados. (o_-)
 */
public final class VitrinaAlmacen {

    private static final Logger LOGGER = LogManager.getLogger("Organellium");
    private static final int PRUNEAR_CADA = 240;        // (o_-)
    private static final int OLVIDO_FRAMES = 480;       // (o_-)
    private static final int AVISO_CADA = 2400;         // (o_-)
    private static final int TAMANO_INICIAL = 16 * 1024; // (o_-)

    private static final IdentityHashMap<RenderSection, CacheSeccion> CACHE = new IdentityHashMap<>(); // (o_-)
    private static final LinkedHashMap<RenderType, ArrayList<Visible>> VISIBLES = new LinkedHashMap<>(); // (o_-)
    private static final BlockPos.MutableBlockPos POS_AUX = new BlockPos.MutableBlockPos(); // (o_-)
    // [DELTA] VITRINA LIT (2026-12-20): origen de la seccion cacheada, relativo a la camara (xyz).
    // La malla cacheada guarda `Position` en coordenadas de SECCION y la traslacion la pone
    // ModelViewMat; el shader de entidad usa `Position` para muestrear el campo de LUMINA, la niebla
    // y la luz dinamica, asi que necesita esta suma. Va por NOMBRE al UBO del vertice
    // (`u_OrgEntityOffset`); vale 0 fuera del cache (camino vivo intacto). (o_-)
    private static final MappedBuffer OFFSET_BUF = new MappedBuffer(4 * Float.BYTES); // (o_-)

    private static ClientLevel nivel;
    private static double camX;
    private static double camY;
    private static double camZ;
    private static long frame;
    private static long reconstrucciones;
    private static long seccionesDibujadas;
    private static long verticesDibujados;
    private static long fallos;
    private static boolean falloPermanente;
    private static boolean logueado;
    private static long ultimoAviso;

    private VitrinaAlmacen() {
    }

    /** El MappedBuffer de `u_OrgEntityOffset`; lo resuelve `Uniforms` por NOMBRE al construir el pipeline. (o_-) */
    public static MappedBuffer offsetBuf() {
        return OFFSET_BUF; // (o_-)
    }

    /** Escribe el origen de la seccion cacheada relativo a la camara (putFloat va en BYTES: 0/4/8/12). (o_-) */
    private static void ponerOffset(double ox, double oy, double oz) {
        OFFSET_BUF.putFloat(0, (float) (ox - camX)); // (o_-)
        OFFSET_BUF.putFloat(4, (float) (oy - camY)); // (o_-)
        OFFSET_BUF.putFloat(8, (float) (oz - camZ)); // (o_-)
        OFFSET_BUF.putFloat(12, 0.0f); // (o_-)
    }

    /** Deja el origen en 0: el resto de draws del UBO de entidad vuelven a `Position` tal cual. (o_-) */
    private static void limpiarOffset() {
        OFFSET_BUF.putFloat(0, 0.0f); // (o_-)
        OFFSET_BUF.putFloat(4, 0.0f); // (o_-)
        OFFSET_BUF.putFloat(8, 0.0f); // (o_-)
        OFFSET_BUF.putFloat(12, 0.0f); // (o_-)
    }

    // ------------------------------------------------------------------ ciclo por frame

    /** Arranca el frame: limpia la lista de dibujo, poda viejas y cambia de nivel si hace falta. (o_-) */
    public static void iniciarFrame(ClientLevel nuevoNivel, double x, double y, double z,
                                    BlockEntityRenderDispatcher despachador) {
        if (nuevoNivel != nivel) {
            limpiar();
            nivel = nuevoNivel;
        }
        camX = x;
        camY = y;
        camZ = z;
        frame++;
        VISIBLES.clear();
        if (nivel == null || falloPermanente || !Vitrina.cacheActiva()) {
            return; // (o_-)
        }
        if (frame % PRUNEAR_CADA == 0) {
            podar();
        }
    }

    /** Suelta todos los buffers y caches (cambio de mundo / salida). (o_-) */
    public static void limpiar() {
        for (CacheSeccion c : CACHE.values()) {
            liberar(c);
        }
        CACHE.clear();
        VISIBLES.clear();
        nivel = null;
        falloPermanente = false;
    }

    private static void podar() {
        var it = CACHE.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<RenderSection, CacheSeccion> e = it.next();
            CacheSeccion c = e.getValue();
            if (frame - c.ultimoUso > OLVIDO_FRAMES) {
                liberar(c);
                it.remove();
            }
        }
    }

    // ------------------------------------------------------------------ preparar seccion

    /**
     * Devuelve el cache vigente de la seccion (o null si no aplica / fallo) y reconstruye si
     * cambio compilada, estado, luz, renderer o apertura de algun cofre. (o_-)
     */
    @Nullable
    public static CacheSeccion preparar(RenderSection seccion, List<BlockEntity> lista,
                                        ClientLevel nivelActual,
                                        BlockEntityRenderDispatcher despachador,
                                        Long2ObjectMap<SortedSet<BlockDestructionProgress>> destruccion) {
        if (falloPermanente || !Vitrina.cacheActiva() || nivelActual == null
                || despachador == null || despachador.camera == null) {
            return null; // (o_-)
        }
        CompiledSection compilada = seccion.getCompiledSection();
        if (compilada == null || compilada == CompiledSection.UNCOMPILED) {
            return null; // (o_-)
        }
        CacheSeccion cache = CACHE.get(seccion);
        if (cache != null) {
            cache.ultimoUso = frame;
            if (cache.fallo) {
                return null; // (o_-)
            }
            if (cache.compilada == compilada && validar(cache, lista, nivelActual, despachador, destruccion)) {
                return cache; // (o_-)
            }
            liberarLotes(cache);
            cache.entradas.clear();
            cache.porBe.clear();
        } else {
            cache = new CacheSeccion();
            cache.ultimoUso = frame;
            CACHE.put(seccion, cache);
        }
        reconstruir(cache, seccion, lista, nivelActual, despachador, destruccion, compilada);
        return cache.fallo ? null : cache;
    }

    private static boolean validar(CacheSeccion cache, List<BlockEntity> lista, ClientLevel nivelActual,
                                   BlockEntityRenderDispatcher despachador,
                                   Long2ObjectMap<SortedSet<BlockDestructionProgress>> destruccion) {
        int idx = 0;
        int n = cache.entradas.size();
        for (BlockEntity be : lista) {
            if (!be.hasLevel() || be.getLevel() != nivelActual) {
                continue; // (o_-)
            }
            BlockPos pos = be.getBlockPos();
            if (esDestruido(pos, destruccion)) {
                continue; // (o_-)
            }
            BlockState estado = be.getBlockState();
            BlockEntityRenderer<?> renderer = despachador.getRenderer(be);
            if (!esCofreRenderer(renderer) && !esCamaRenderer(renderer)) {
                continue; // (o_-)
            }
            int luz;
            int color = 0;
            boolean pareja = false;
            if (esCofreRenderer(renderer)) {
                if (!(be instanceof LidBlockEntity lid) || !esCofreValido(be, estado)) {
                    continue; // (o_-)
                }
                luz = luzCofre(be, lid, estado, nivelActual, esDoble(estado));
                if (luz < 0) {
                    continue; // (o_-)
                }
            } else {
                if (!(be instanceof BedBlockEntity cama) || !esCamaValida(be, estado)) {
                    continue; // (o_-)
                }
                color = cama.getColor().getId();
                if (idx < n) {
                    pareja = cache.entradas.get(idx).pareja;
                } else {
                    pareja = parejaCama(estado, nivelActual, pos);
                }
                luz = luzCama(estado, nivelActual, pos, pareja);
            }
            if (idx >= n) {
                return false; // (o_-)
            }
            Entrada e = cache.entradas.get(idx++);
            if (e.be != be || e.estado != estado || e.luz != luz || e.renderer != renderer
                    || e.color != color || e.pareja != pareja) {
                return false; // (o_-)
            }
        }
        return idx == n;
    }

    // ------------------------------------------------------------------ reconstruir cache

    private static void reconstruir(CacheSeccion cache, RenderSection seccion, List<BlockEntity> lista,
                                    ClientLevel nivelActual, BlockEntityRenderDispatcher despachador,
                                    Long2ObjectMap<SortedSet<BlockDestructionProgress>> destruccion,
                                    CompiledSection compilada) {
        reconstrucciones++;
        cache.compilada = compilada;
        cache.fallo = false;
        liberarLotes(cache);
        cache.entradas.clear();
        cache.porBe.clear();

        final int ox = seccion.xOffset();
        final int oy = seccion.yOffset();
        final int oz = seccion.zOffset();
        final PoseStack pose = new PoseStack();
        final Grabadora grabandora = new Grabadora();
        final List<Entrada> nuevas = new ArrayList<>();
        try {
            for (BlockEntity be : lista) {
                if (!be.hasLevel() || be.getLevel() != nivelActual) {
                    continue; // (o_-)
                }
                BlockPos pos = be.getBlockPos();
                if (esDestruido(pos, destruccion)) {
                    continue; // (o_-)
                }
                BlockState estado = be.getBlockState();
                BlockEntityRenderer<?> renderer = despachador.getRenderer(be);
                if (!esCofreRenderer(renderer) && !esCamaRenderer(renderer)) {
                    continue; // (o_-)
                }
                int luz;
                int color = 0;
                boolean pareja = false;
                if (esCofreRenderer(renderer)) {
                    if (!(be instanceof LidBlockEntity lid) || !esCofreValido(be, estado)) {
                        continue; // (o_-)
                    }
                    luz = luzCofre(be, lid, estado, nivelActual, esDoble(estado));
                    if (luz < 0) {
                        continue; // (o_-)
                    }
                } else {
                    if (!(be instanceof BedBlockEntity cama) || !esCamaValida(be, estado)) {
                        continue; // (o_-)
                    }
                    color = cama.getColor().getId();
                    pareja = parejaCama(estado, nivelActual, pos);
                    luz = luzCama(estado, nivelActual, pos, pareja);
                }
                pose.pushPose();
                try {
                    pose.translate((double) (pos.getX() - ox), (double) (pos.getY() - oy),
                            (double) (pos.getZ() - oz));
                    renderizarDirecto(renderer, be, pose, grabandora, luz);
                } finally {
                    pose.popPose();
                }
                if (grabandora.fallo) {
                    throw new IllegalStateException("RenderType no soportado en BE estatico");
                }
                nuevas.add(new Entrada(be, estado, luz, color, pareja, renderer, cajaDe(renderer, be)));
            }
            List<Lote> lotes = grabandora.construirLotes();
            cache.lotes = lotes;
            cache.entradas.addAll(nuevas);
            for (Entrada e : nuevas) {
                cache.porBe.put(e.be, e);
            }
            if (!logueado && !lotes.isEmpty()) {
                logueado = true;
                LOGGER.info("[vitrina] cache estatico de BE activo (cofres cerrados y camas; lotes={} entradas={})",
                        lotes.size(), nuevas.size());
            }
        } catch (Throwable t) {
            grabandora.cerrar();
            liberarLotes(cache);
            cache.entradas.clear();
            cache.porBe.clear();
            cache.fallo = true;
            fallos++;
            LOGGER.warn("[vitrina] cache deshabilitado en esta seccion: {}", t.toString());
        }
    }

    // ------------------------------------------------------------------ dibujo de lo visible

    /** Marca una seccion cacheada para dibujarla en la fase de lotes. (o_-) */
    public static void anotarVisible(RenderSection seccion, CacheSeccion cache) {
        if (cache == null || cache.lotes.isEmpty()) {
            return; // (o_-)
        }
        int ox = seccion.xOffset();
        int oy = seccion.yOffset();
        int oz = seccion.zOffset();
        for (Lote lote : cache.lotes) {
            ArrayList<Visible> lista = VISIBLES.computeIfAbsent(lote.tipo, k -> new ArrayList<>());
            lista.add(new Visible(lote.vertexBuffer, lote.vertexCount, ox, oy, oz));
        }
    }

    /** Dibuja los lotes visibles agrupados por RenderType con el pipeline de siempre. (o_-) */
    public static void dibujar() {
        if (VISIBLES.isEmpty() || falloPermanente) {
            return; // (o_-)
        }
        try (RenderStateSnapshot ignored = RenderStateSnapshot.capture()) {
            Renderer renderer = Renderer.getInstance();
            for (Map.Entry<RenderType, ArrayList<Visible>> entrada : VISIBLES.entrySet()) {
                RenderType tipo = entrada.getKey();
                List<Visible> lista = entrada.getValue();
                if (lista.isEmpty()) {
                    continue; // (o_-)
                }
                boolean estadoPuesto = false;
                try {
                    tipo.setupRenderState();
                    estadoPuesto = true;
                    var shader = RenderSystem.getShader();
                    if (shader == null) {
                        continue; // (o_-)
                    }
                    VertexFormat formato = tipo.format();
                    GraphicsPipeline pipeline = ((ShaderMixed) shader).getPipeline(formato);
                    if (pipeline == null) {
                        continue; // (o_-)
                    }
                    VRenderSystem.setPrimitiveTopology(tipo.mode());
                    if (!renderer.bindGraphicsPipeline(pipeline)) {
                        continue; // (o_-)
                    }
                    VTextureSelector.bindShaderTextures(pipeline);
                    Matrix4fStack pila = RenderSystem.getModelViewStack();
                    for (Visible v : lista) {
                        pila.pushMatrix();
                        try {
                            // [DELTA] VITRINA CACHE (2026-12-19): `translate` multiplica a la
                            // derecha (rotation * T); `translation` REEMPLAZA la matriz y tiraba
                            // la rotacion de camara (medido: geometria fuera de cuadro). (o_-)
                            pila.translate((float) (v.ox - camX), (float) (v.oy - camY),
                                    (float) (v.oz - camZ));
                            RenderSystem.applyModelViewMatrix();
                            // [DELTA] VITRINA LIT (2026-12-20): la geometria se traslada por
                            // ModelViewMat, pero el shader muestrea el campo de LUMINA, la niebla y la
                            // luz dinamica con `Position` (coordenadas de seccion) => el origen de la
                            // seccion viaja por `u_OrgEntityOffset`. Sin esto el cofre/cama leia el
                            // campo en la seccion equivocada y se veia mal iluminado. (o_-)
                            ponerOffset(v.ox, v.oy, v.oz);
                            shader.apply();
                            renderer.uploadAndBindUBOs(pipeline);
                            DrawerCached.dibujar(v.vertexBuffer, v.vertexCount);
                            seccionesDibujadas++;
                            verticesDibujados += v.vertexCount;
                        } finally {
                            limpiarOffset(); // (o_-)
                            pila.popMatrix();
                            RenderSystem.applyModelViewMatrix();
                        }
                    }
                } catch (Throwable t) {
                    fallos++;
                    falloPermanente = true;
                    LOGGER.warn("[vitrina] fallo dibujando cache, se vuelve al camino vivo: {}", t.toString());
                } finally {
                    if (estadoPuesto) {
                        tipo.clearRenderState();
                    }
                }
            }
        }
        if (frame - ultimoAviso >= AVISO_CADA) {
            ultimoAviso = frame;
            LOGGER.info("[vitrina] cache: secciones={} reconstrucciones={} dibujos={} vertices={} fallos={}",
                    CACHE.size(), reconstrucciones, seccionesDibujadas, verticesDibujados, fallos);
        }
    }

    // ------------------------------------------------------------------ reglas de cofre

    private static boolean esDestruido(BlockPos pos,
                                       Long2ObjectMap<SortedSet<BlockDestructionProgress>> destruccion) {
        if (destruccion == null || destruccion.isEmpty()) {
            return false; // (o_-)
        }
        SortedSet<BlockDestructionProgress> set = destruccion.get(pos.asLong());
        return set != null && !set.isEmpty();
    }

    private static boolean esCofreRenderer(@Nullable BlockEntityRenderer<?> renderer) {
        return renderer != null && renderer.getClass() == ChestRenderer.class;
    }

    private static boolean esCamaRenderer(@Nullable BlockEntityRenderer<?> renderer) {
        return renderer != null && renderer.getClass() == BedRenderer.class;
    }

    private static boolean esCofreValido(BlockEntity be, BlockState estado) {
        return be.getType().isValid(estado) && estado.getBlock() instanceof AbstractChestBlock<?>;
    }

    private static boolean esCamaValida(BlockEntity be, BlockState estado) {
        return be.getType().isValid(estado)
                && estado.getBlock() instanceof BedBlock
                && estado.hasProperty(BedBlock.PART)
                && estado.hasProperty(BedBlock.FACING);
    }

    private static boolean esDoble(BlockState estado) {
        return estado.hasProperty(ChestBlock.TYPE)
                && estado.hasProperty(ChestBlock.FACING)
                && estado.getValue(ChestBlock.TYPE) != ChestType.SINGLE; // (o_-)
    }

    /**
     * Una cama tiene su mitad vecina valida? Mismo contrato que `DoubleBlockCombiner.
     * combineWithNeigbour` para el `BrightnessCombiner` de `BedRenderer`. Solo se llama al
     * reconstruir la seccion (no por frame). (o_-)
     */
    private static boolean parejaCama(BlockState estado, ClientLevel nivelActual, BlockPos pos) {
        if (!(estado.getBlock() instanceof BedBlock)
                || !estado.hasProperty(BedBlock.PART) || !estado.hasProperty(BedBlock.FACING)) {
            return false; // (o_-)
        }
        Direction dir = BedBlock.getConnectedDirection(estado);
        POS_AUX.set(pos.getX() + dir.getStepX(), pos.getY() + dir.getStepY(),
                pos.getZ() + dir.getStepZ());
        BlockState vecino = nivelActual.getBlockState(POS_AUX);
        if (!vecino.is(estado.getBlock())
                || !vecino.hasProperty(BedBlock.PART) || !vecino.hasProperty(BedBlock.FACING)) {
            return false; // (o_-)
        }
        if (vecino.getValue(BedBlock.PART) == estado.getValue(BedBlock.PART)
                || vecino.getValue(BedBlock.FACING) != estado.getValue(BedBlock.FACING)) {
            return false; // (o_-)
        }
        return nivelActual.getBlockEntity(POS_AUX) instanceof BedBlockEntity;
    }

    /** Luz empacada de una cama (la misma que `BrightnessCombiner` de `BedRenderer`). (o_-) */
    private static int luzCama(BlockState estado, ClientLevel nivelActual, BlockPos pos, boolean pareja) {
        int luz = LevelRenderer.getLightColor(nivelActual, estado, pos);
        if (!pareja) {
            return luz; // (o_-)
        }
        Direction dir = BedBlock.getConnectedDirection(estado);
        POS_AUX.set(pos.getX() + dir.getStepX(), pos.getY() + dir.getStepY(),
                pos.getZ() + dir.getStepZ());
        int luzVecina = LevelRenderer.getLightColor(nivelActual, estado, POS_AUX);
        return LightTexture.pack(
                Math.max(LightTexture.block(luz), LightTexture.block(luzVecina)),
                Math.max(LightTexture.sky(luz), LightTexture.sky(luzVecina))); // (o_-)
    }

    /**
     * Luz empacada del cofre (la misma que usa `ChestRenderer` con `BrightnessCombiner`) o -1 si
     * el cofre no esta cerrado / falta el vecino de un doble. Funcion pura salvo el getBlockEntity
     * del vecino. (o_-)
     */
    private static int luzCofre(BlockEntity be, LidBlockEntity lid, BlockState estado,
                                ClientLevel nivelActual, boolean doble) {
        if (lid.getOpenNess(0.0f) != 0.0f || lid.getOpenNess(1.0f) != 0.0f) {
            return -1; // (o_-)
        }
        BlockPos pos = be.getBlockPos();
        int luz = LevelRenderer.getLightColor(nivelActual, estado, pos);
        if (!doble) {
            return luz; // (o_-)
        }
        Direction dir = ChestBlock.getConnectedDirection(estado);
        POS_AUX.set(pos.getX() + dir.getStepX(), pos.getY() + dir.getStepY(),
                pos.getZ() + dir.getStepZ());
        BlockEntity vecino = nivelActual.getBlockEntity(POS_AUX);
        if (!(vecino instanceof LidBlockEntity lidVecino)) {
            return -1; // (o_-)
        }
        if (lidVecino.getOpenNess(0.0f) != 0.0f || lidVecino.getOpenNess(1.0f) != 0.0f) {
            return -1; // (o_-)
        }
        int luzVecina = LevelRenderer.getLightColor(nivelActual, vecino.getBlockState(), POS_AUX);
        return LightTexture.pack(
                Math.max(LightTexture.block(luz), LightTexture.block(luzVecina)),
                Math.max(LightTexture.sky(luz), LightTexture.sky(luzVecina))); // (o_-)
    }

    // ------------------------------------------------------------------ helpers genericos

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void renderizarDirecto(BlockEntityRenderer renderer, BlockEntity be, PoseStack pose,
                                          MultiBufferSource src, int luz) {
        renderer.render(be, 0.0f, pose, src, luz, OverlayTexture.NO_OVERLAY); // (o_-)
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static AABB cajaDe(BlockEntityRenderer renderer, BlockEntity be) {
        return renderer.getRenderBoundingBox(be); // (o_-)
    }

    private static void liberarLotes(CacheSeccion cache) {
        if (cache.lotes != null) {
            for (Lote lote : cache.lotes) {
                lote.vertexBuffer.freeBuffer(); // (o_-)
            }
            cache.lotes.clear();
        }
    }

    private static void liberar(CacheSeccion cache) {
        liberarLotes(cache);
        cache.entradas.clear();
        cache.porBe.clear();
        cache.compilada = null;
    }

    // ------------------------------------------------------------------ tipos internos

    /** Una seccion con su cache vigente. (o_-) */
    public static final class CacheSeccion {
        CompiledSection compilada;
        List<Lote> lotes = new ArrayList<>();
        final List<Entrada> entradas = new ArrayList<>();
        final IdentityHashMap<BlockEntity, Entrada> porBe = new IdentityHashMap<>();
        long ultimoUso;
        boolean fallo;

        /** La entrada del BE si esta en el cache (null si debe ir por el camino vivo). (o_-) */
        @Nullable
        public Entrada entrada(BlockEntity be) {
            return this.porBe.get(be); // (o_-)
        }

        /** El BE cacheado pasa la visibilidad de este frame? (o_-) */
        public boolean visible(Entrada e, boolean cullingActivo, VFrustum frustum, boolean cajaFina) {
            BlockPos pos = e.be.getBlockPos();
            double dx = (double) pos.getX() + 0.5 - camX;
            double dy = (double) pos.getY() + 0.5 - camY;
            double dz = (double) pos.getZ() + 0.5 - camZ;
            // [DELTA] VITRINA CACHE (2026-12-19): mismo contrato que `BlockEntityRenderer.
            // shouldRender` por defecto (distancia estricta < getViewDistance) pero SIN crear un
            // Vec3 por BE y por frame; los renderers cacheados son `ChestRenderer` y `BedRenderer`
            // exactos y no lo sobrescriben. (o_-)
            double vista = (double) e.renderer.getViewDistance();
            double d2 = dx * dx + dy * dy + dz * dz;
            if (d2 >= vista * vista) {
                return false; // (o_-)
            }
            if (!cullingActivo) {
                return true; // (o_-)
            }
            if (!Vitrina.enDistancia(dx, dy, dz, Vitrina.distanciaActual())) {
                return false; // (o_-)
            }
            if (frustum != null) {
                if (cajaFina) {
                    AABB caja = e.caja;
                    if (caja == null || (!caja.isInfinite() && !frustum.isVisible(caja))) {
                        return false; // (o_-)
                    }
                } else {
                    float x1 = (float) (pos.getX() - 1);
                    float y1 = (float) (pos.getY() - 1);
                    float z1 = (float) (pos.getZ() - 1);
                    float x2 = (float) (pos.getX() + 2);
                    float y2 = (float) (pos.getY() + 2);
                    float z2 = (float) (pos.getZ() + 2);
                    if (!frustum.testFrustum(x1, y1, z1, x2, y2, z2)) {
                        return false; // (o_-)
                    }
                }
            }
            return true;
        }
    }

    /** Datos de un BE cacheado (identidad, estado, luz, color de cama, pareja, renderer y caja). (o_-) */
    public static final class Entrada {
        final BlockEntity be;
        final BlockState estado;
        final int luz;
        final int color;
        final boolean pareja;
        final BlockEntityRenderer<?> renderer;
        final AABB caja;

        Entrada(BlockEntity be, BlockState estado, int luz, int color, boolean pareja,
                BlockEntityRenderer<?> renderer, AABB caja) {
            this.be = be;
            this.estado = estado;
            this.luz = luz;
            this.color = color;
            this.pareja = pareja;
            this.renderer = renderer;
            this.caja = caja;
        }
    }

    /** Un buffer persistente por RenderType dentro de una seccion. (o_-) */
    private static final class Lote {
        final RenderType tipo;
        final VertexBuffer vertexBuffer;
        final int vertexCount;

        Lote(RenderType tipo, VertexBuffer vertexBuffer, int vertexCount) {
            this.tipo = tipo;
            this.vertexBuffer = vertexBuffer;
            this.vertexCount = vertexCount;
        }
    }

    /** Una seccion visible anotada para el dibujo de este frame. (o_-) */
    private record Visible(VertexBuffer vertexBuffer, int vertexCount, int ox, int oy, int oz) {
    }

    /** Dibuja un VertexBuffer persistente por el Drawer del motor (index buffer de quads). (o_-) */
    private static final class DrawerCached {
        private DrawerCached() {
        }

        static void dibujar(VertexBuffer vb, int vertexCount) {
            Renderer.getDrawer().drawCached(vb, vertexCount); // (o_-)
        }
    }

    // ------------------------------------------------------------------ grabadora de geometria

    /** Captura los vertices de uno o mas BE en buffers de CPU por RenderType. (o_-) */
    private static final class Grabadora implements MultiBufferSource {
        private static final VertexConsumer NOOP = new NoOpVertexConsumer();
        private final LinkedHashMap<RenderType, Captura> capturas = new LinkedHashMap<>();
        boolean fallo;

        @Override
        public VertexConsumer getBuffer(RenderType renderType) {
            if (!permitido(renderType)) {
                this.fallo = true;
                return NOOP; // (o_-)
            }
            Captura c = this.capturas.get(renderType);
            if (c == null) {
                c = new Captura(renderType);
                this.capturas.put(renderType, c);
            }
            return c.builder; // (o_-)
        }

        private static boolean permitido(RenderType rt) {
            return rt != null
                    && rt.format() == DefaultVertexFormat.NEW_ENTITY
                    && rt.mode() == VertexFormat.Mode.QUADS
                    && !rt.sortOnUpload()
                    && !rt.isOutline(); // (o_-)
        }

        List<Lote> construirLotes() {
            List<Lote> lotes = new ArrayList<>();
            try {
                for (Captura c : this.capturas.values()) {
                    try {
                        MeshData md = c.builder.build();
                        if (md == null) {
                            continue; // (o_-)
                        }
                        try {
                            MeshData.DrawState ds = md.drawState();
                            int vertexCount = ds.vertexCount();
                            if (vertexCount > 0) {
                                VertexFormat formato = ds.format();
                                int vertexSize = formato.getVertexSize();
                                int bytes = vertexSize * vertexCount;
                                ByteBuffer src = md.vertexBuffer();
                                VertexBuffer vb = new VertexBuffer(bytes, MemoryTypes.HOST_MEM);
                                try {
                                    vb.copyToVertexBuffer(vertexSize, vertexCount, src);
                                } catch (Throwable t) {
                                    vb.freeBuffer();
                                    throw t;
                                }
                                lotes.add(new Lote(c.tipo, vb, vertexCount));
                            }
                        } finally {
                            md.close();
                        }
                    } finally {
                        c.cerrar();
                    }
                }
            } catch (Throwable t) {
                for (Lote l : lotes) {
                    l.vertexBuffer.freeBuffer(); // (o_-)
                }
                this.cerrar();
                throw t;
            }
            this.capturas.clear();
            return lotes;
        }

        void cerrar() {
            for (Captura c : this.capturas.values()) {
                c.cerrar();
            }
            this.capturas.clear();
        }
    }

    /** Un BufferBuilder de captura por RenderType (con su ByteBufferBuilder). (o_-) */
    private static final class Captura {
        final RenderType tipo;
        final ByteBufferBuilder buffer;
        final BufferBuilder builder;
        private boolean cerrado;

        Captura(RenderType tipo) {
            this.tipo = tipo;
            this.buffer = new ByteBufferBuilder(TAMANO_INICIAL);
            this.builder = new BufferBuilder(this.buffer, tipo.mode(), tipo.format());
        }

        void cerrar() {
            if (!this.cerrado) {
                this.cerrado = true;
                this.buffer.close(); // (o_-)
            }
        }
    }

    /** VertexConsumer que no escribe nada (solo se usa cuando la captura falla). (o_-) */
    private static final class NoOpVertexConsumer implements VertexConsumer {
        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            return this; // (o_-)
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            return this; // (o_-)
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            return this; // (o_-)
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this; // (o_-)
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this; // (o_-)
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this; // (o_-)
        }
    }
}
