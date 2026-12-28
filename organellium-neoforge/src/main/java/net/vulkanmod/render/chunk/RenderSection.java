// [DELTA] Organellium (2026-10-22): resortTransparency() filtra por requiresDynamicSorting(): solo
// las secciones DYNAMIC gastan un slot de los 15 por frame. (^-^)
package net.vulkanmod.render.chunk;

import com.google.common.collect.Sets;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.chunk.buffer.SectionTable;
import net.vulkanmod.render.chunk.build.RenderRegion;
import net.vulkanmod.render.chunk.build.RenderRegionBuilder;
import net.vulkanmod.render.chunk.build.TaskDispatcher;
import net.vulkanmod.render.chunk.build.task.BuildTask;
import net.vulkanmod.render.chunk.build.task.ChunkTask;
import net.vulkanmod.render.chunk.build.task.CompiledSection;
import net.vulkanmod.render.chunk.build.task.SortTransparencyTask;
import net.vulkanmod.render.chunk.graph.GraphDirections;
import net.vulkanmod.render.chunk.graph.SectionGraphSolver;
import net.vulkanmod.render.chunk.util.Util;
import net.vulkanmod.render.vertex.TerrainRenderType;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

public class RenderSection {
    static final Map<RenderSection, Set<BlockEntity>> globalBlockEntitiesMap = new Reference2ReferenceOpenHashMap<>();

    // [DELTA] LUMINA PERF (2026-12-21): la duracion y la conversion a ms son publicas para que el
    // area y el kernel de tabla usen el MISMO numero (el shader declara FADE_MS = 400u; gate
    // `FadeEnTablaTest`). (o_-)
    public static final long FADE_DURATION_NANOS = 400_000_000L;
    public static final int FADE_DURATION_MS = (int) (FADE_DURATION_NANOS / 1_000_000L);
    private static long lastFadeStartNanos = System.nanoTime() - FADE_DURATION_NANOS;

    /** Milisegundos del reloj monotono en 32 bits (el kernel resta en unsigned). (o_-) */
    public static int aMs(long nanos) {
        return (int) Math.floorDiv(nanos, 1_000_000L);
    }

    private ChunkArea chunkArea;
    // [DELTA] CULLING 2.0 (2026-12-20): indice estable en SectionGrid.sections para el snapshot. (o_-)
    public int gridIndex = -1;
    public byte frustumIndex;
    public int lastFrame = -1; // [DELTA] CULLING 2.0 F1: int, no short. (o_-)

    // [DELTA] (2026-10-29) F3/F4: slot en la tabla de secciones del area (-1 si no esta). (o_o)
    private int tableSlot = -1;
    private int lastFrame2 = -1;

    public byte adjDirs;
    public RenderSection
            adjDown, adjUp,
            adjNorth, adjSouth,
            adjWest, adjEast;

    private final CompileStatus compileStatus = new CompileStatus();

    private boolean dirty = true;
    private boolean playerChanged;

    // [DELTA] LUMINA PERF (2026-12-21): ESPEJO PLANO del estado volatil para el snapshot del grafo
    // (ver `SectionGrid.graphVis`/`graphFlags`). `syncGraphMirror` se llama en cada setter que
    // cambia uno de esos campos: una escritura en array por mutacion y el render thread deja de
    // recorrer las 10.584 secciones cada frame. (o_-)
    private long[] graphVis;
    private byte[] graphFlags;
    private int[] graphFrame;
    private int graphIdx;

    public void bindGraphMirror(long[] vis, byte[] flags, int[] frames, int idx) {
        this.graphVis = vis;
        this.graphFlags = flags;
        this.graphFrame = frames;
        this.graphIdx = idx;
        syncGraphMirror();
    }

    private void syncGraphMirror() {
        if (this.graphFlags == null) {
            return;
        }
        byte f = 0;
        if (this.compileStatus.compiledSection != CompiledSection.UNCOMPILED) {
            f |= SectionGraphSolver.FLAG_COMPILED;
        }
        if (this.completelyEmpty) {
            f |= SectionGraphSolver.FLAG_EMPTY;
        }
        if (this.containsBlockEntities) {
            f |= SectionGraphSolver.FLAG_HAS_BE;
        }
        if (this.dirty) {
            f |= SectionGraphSolver.FLAG_DIRTY;
            if (this.playerChanged) {
                f |= SectionGraphSolver.FLAG_DIRTY_PLAYER;
            }
        }
        this.graphFlags[this.graphIdx] = f;
        this.graphVis[this.graphIdx] = this.visibility;
    }

    // [DELTA] (2026-10-29) Paso 6 (H3): desde cuando esta sucia. Arranca en CERO y solo se fija cuando
// algo la invalida DESPUES de existir: si arrancara en el instante de construccion, las secciones
// creadas al cargar el mundo medirian "tiempo desde el arranque" (medido: 3,5 a 8,5 s, que es el
// reloj de la sesion, no la espera de nadie). Un cronometro mal inicializado no da error, da una
// cola de segundos que parece un problema gravisimo. (x_x)
    private long dirtySinceNanos;
    private boolean completelyEmpty = true;
    private boolean containsBlockEntities = false;
    private boolean reflective = false;
    private long fadeStartNanos = System.nanoTime() - FADE_DURATION_NANOS;
    private int occlusionCache;

    public long visibility;

    public int xOffset, yOffset, zOffset;

    private final DrawBuffers.DrawParameters[] drawParametersArray;

    public byte mainDir;
    public byte directions;
    public byte sourceDirs;
    public byte steps;
    public byte directionChanges;

    public RenderSection(int index, int x, int y, int z) {
        this.xOffset = x;
        this.yOffset = y;
        this.zOffset = z;

        this.drawParametersArray = new DrawBuffers.DrawParameters[TerrainRenderType.VALUES.length];
        for (int i = 0; i < this.drawParametersArray.length; ++i) {
            this.drawParametersArray[i] = new DrawBuffers.DrawParameters();
        }
    }

    public void setOrigin(int x, int y, int z) {
        this.reset();

        this.xOffset = x;
        this.yOffset = y;
        this.zOffset = z;
    }

    public void addDir(int direction) {
        sourceDirs |= (byte) (1 << direction);
    }

    public void setDirections(byte dirs, int direction) {
        this.directions = (byte) (this.directions | dirs | 1 << direction);
    }

    void setDirectionChanges(byte i) {
        this.directionChanges = i;
    }

    public boolean hasDirection(byte dir) {
        return (this.directions & (1 << dir)) > 0;
    }

    public boolean hasMainDirection() {
        return this.sourceDirs != 0;
    }

    public void setAdjacent(RenderSection adjacent, int direction) {

        switch (direction) {
            case GraphDirections.DOWN -> {
                this.adjDown = adjacent;
                adjacent.adjUp = this;
                addAdjDir(adjacent, direction);
            }

            case GraphDirections.UP -> {
                this.adjUp = adjacent;
                adjacent.adjDown = this;
                addAdjDir(adjacent, direction);
            }

            case GraphDirections.NORTH -> {
                this.adjNorth = adjacent;
                adjacent.adjSouth = this;
                addAdjDir(adjacent, direction);
            }

            case GraphDirections.SOUTH -> {
                this.adjSouth = adjacent;
                adjacent.adjNorth = this;
                addAdjDir(adjacent, direction);
            }

            case GraphDirections.WEST -> {
                this.adjWest = adjacent;
                adjacent.adjEast = this;
                addAdjDir(adjacent, direction);
            }

            case GraphDirections.EAST -> {
                this.adjEast = adjacent;
                adjacent.adjWest = this;
                addAdjDir(adjacent, direction);
            }
        }

    }

    public void resetAdjacent(int direction) {

        RenderSection adjacent;
        switch (direction) {
            case GraphDirections.DOWN -> {
                adjacent = this.adjDown;

                if (adjacent != null) {
                    adjacent.adjUp = null;
                    removeAdjDir(adjacent, direction);
                }
            }

            case GraphDirections.UP -> {
                adjacent = this.adjUp;

                if (adjacent != null) {
                    adjacent.adjDown = null;
                    removeAdjDir(adjacent, direction);
                }
            }

            case GraphDirections.NORTH -> {
                adjacent = this.adjNorth;

                if (adjacent != null) {
                    adjacent.adjSouth = null;
                    removeAdjDir(adjacent, direction);
                }
            }

            case GraphDirections.SOUTH -> {
                adjacent = this.adjSouth;

                if (adjacent != null) {
                    adjacent.adjNorth = null;
                    removeAdjDir(adjacent, direction);
                }
            }

            case GraphDirections.WEST -> {
                adjacent = this.adjWest;

                if (adjacent != null) {
                    adjacent.adjEast = null;
                    removeAdjDir(adjacent, direction);
                }
            }

            case GraphDirections.EAST -> {
                adjacent = this.adjEast;

                if (adjacent != null) {
                    adjacent.adjWest = null;
                    removeAdjDir(adjacent, direction);
                }
            }
        }

    }

    private void addAdjDir(RenderSection adjacent, int direction) {
        this.adjDirs |= (byte) (1 << direction);
        adjacent.adjDirs |= (byte) (1 << Util.getOppositeDirIdx((byte) direction));
    }

    private void removeAdjDir(RenderSection adjacent, int direction) {
        this.adjDirs &= (byte) ~(1 << direction);
        adjacent.adjDirs &= (byte) ~(1 << Util.getOppositeDirIdx((byte) direction));
    }

    public boolean resortTransparency(TaskDispatcher taskDispatcher) {
        CompiledSection compiledSection = this.getCompiledSection();

        if (this.compileStatus.sortTask != null) {
            this.compileStatus.sortTask.cancel();
        }

        if (!compiledSection.hasTransparencyState()) {
            return false;
        }

        // [DELTA] (2026-10-22) EL AHORRO: solo las secciones DYNAMIC (agua + cristal en la misma
        // seccion: normales distintas) cambian de orden con la camara. NONE y STATIC salen de la
        // cola para siempre => los 15 slots/frame de WorldRenderer.sortTranslucentSections se
        // gastan SOLO donde importa (antes se gastaban en agua de un solo plano). (^-^)
        if (!compiledSection.requiresDynamicSorting()) {
            return false;
        }

        this.compileStatus.sortTask = new SortTransparencyTask(this);
        taskDispatcher.schedule(this.compileStatus.sortTask);
        return true;
    }

    /**
     * [DELTA] (2026-10-29) G3: suelta el trabajo de orden que hubiera pendiente en CPU.
     *
     * <p>Con el sort en GPU este trabajo NO debe correr: los dos escriben el mismo index buffer y el
     * que llegue tarde gana, asi que el orden acabase dependiendo de una carrera. Se llama al aceptar
     * la seccion en el camino de GPU. (x_x)</p>
     */
    public void cancelPendingSort() {
        if (this.compileStatus.sortTask != null) {
            this.compileStatus.sortTask.cancel();
            this.compileStatus.sortTask = null;
        }
    }

    public boolean rebuildChunkAsync(TaskDispatcher dispatcher, RenderRegionBuilder renderRegionCache) {
        // [DELTA] (2026-10-28) Cauce-V C1: la presion de vuelta se consulta ANTES de crear la
        // region; si no cabe, no se paga la copia de 27 secciones para tirarla. (o_o)
        if (!dispatcher.canSchedule()) {
            return false;
        }

        BuildTask chunkCompileTask = this.createCompileTask(renderRegionCache);

        if (chunkCompileTask == null)
            return false;

        // [DELTA] (2026-10-28) Cauce-V C1: si la presion de vuelta rechaza, se suelta el payload
        // (las copias de paleta) y la seccion se queda sucia para el frame siguiente. (o_o)
        if (!dispatcher.scheduleTask(chunkCompileTask)) {
            chunkCompileTask.discard();
            return false;
        }

        return true;
    }

    public void rebuildChunkSync(TaskDispatcher dispatcher, RenderRegionBuilder renderRegionCache) {
    }

    public BuildTask createCompileTask(RenderRegionBuilder renderRegionCache) {
        boolean flag = this.cancelTasks();

        Level level = WorldRenderer.getLevel();
        int secX = xOffset >> 4;
        int secZ = zOffset >> 4;
        int secY = yOffset >> 4;

        if (!ChunkStatusMap.INSTANCE.chunkRenderReady(secX, secZ))
            return null;

        RenderRegion renderRegion = renderRegionCache.createRegion(level, secX, secY, secZ);

        boolean flag1 = this.compileStatus.compiledSection == CompiledSection.UNCOMPILED;
        this.compileStatus.buildTask = ChunkTask.createBuildTask(this, renderRegion, !flag1 || flag);
        return this.compileStatus.buildTask;
    }

    protected boolean cancelTasks() {
        boolean flag = false;
        if (this.compileStatus.buildTask != null) {
            this.compileStatus.buildTask.cancel();
            this.compileStatus.buildTask = null;
            flag = true;
        }

        if (this.compileStatus.sortTask != null) {
            this.compileStatus.sortTask.cancel();
            this.compileStatus.sortTask = null;
        }

        return flag;
    }

    public void setNotDirty() {
        this.dirty = false;
        this.playerChanged = false;
        syncGraphMirror(); // [DELTA] LUMINA PERF (2026-12-21) (o_-)
    }

    public boolean isDirty() {
        return this.dirty;
    }

    public boolean isDirtyFromPlayer() {
        return this.dirty && this.playerChanged;
    }

    public int xOffset() {
        return xOffset;
    }

    public int yOffset() {
        return yOffset;
    }

    public int zOffset() {
        return zOffset;
    }

    public DrawBuffers.DrawParameters getDrawParameters(TerrainRenderType renderType) {
        // [DELTA] (2026-10-29) REVERTIDO: la vista sobre la tabla ROMPIA el mundo (geometria en
        // offsets equivocados, sabanas verdes gigantes). La tabla se queda para F4, pero los
        // parametros vuelven al objeto hasta que el slot este verificado contra el origen del
        // area y el indice de tipo acotado. (x_x)
        return drawParametersArray[renderType.ordinal()];
    }

    public void markFadeStart(long now) {
        this.fadeStartNanos = now;
        lastFadeStartNanos = now;
        // [DELTA] LUMINA PERF (2026-12-21): el fade entra en la TABLA (G1-bis). El area recuerda
        // que tiene secciones desvaneciendose (para el pase de fade) y el registro guarda el
        // instante en ms; el kernel calcula el alfa por frame sin que la CPU reescriba nada. (o_-)
        ChunkArea area = this.chunkArea;
        if (area != null) {
            area.markFade(now);
            int slot = tableSlot();
            if (slot >= 0) {
                SectionTable table = area.sectionTable();
                int ms = aMs(now);
                for (int type = 0; type < TerrainRenderType.VALUES.length; type++) {
                    table.setFadeStartMs(slot, type, ms);
                }
            }
        }
    }

    public int fadeAlpha127(long now) {
        long age = now - this.fadeStartNanos;
        if (age >= FADE_DURATION_NANOS)
            return 127;
        if (age <= 0)
            return 0;
        return (int) (age * 127L / FADE_DURATION_NANOS);
    }

    /** Instante de inicio del fade de ESTA seccion, en ms del reloj (para la tabla). (o_-) */
    public int fadeStartMs() {
        return aMs(this.fadeStartNanos);
    }

    public static boolean anyFading(long now) {
        return Initializer.CONFIG.chunkFadeIn && now - lastFadeStartNanos < FADE_DURATION_NANOS;
    }

    public boolean occlusionHidden() {
        int stamp = net.vulkanmod.render.culling.DepthOcclusion.frameStamp() & 0x7FFFFFFF;
        int cached = this.occlusionCache;
        if ((cached >>> 1) == stamp) {
            return (cached & 1) != 0;
        }
        boolean hidden = net.vulkanmod.render.culling.DepthOcclusion.hidden(
                this.xOffset, this.yOffset, this.zOffset,
                this.xOffset + 16.0, this.yOffset + 16.0, this.zOffset + 16.0, 0.5);
        this.occlusionCache = (stamp << 1) | (hidden ? 1 : 0);
        return hidden;
    }

    public void setChunkArea(ChunkArea chunkArea) {
        this.chunkArea = chunkArea;

        this.frustumIndex = chunkArea.getFrustumIndex(xOffset, yOffset, zOffset);

        // [DELTA] (2026-10-29) F3/F4: la seccion se ata a SU slot de la tabla del area. Es una
        // funcion pura de la posicion, asi que moverse de area o reconstruirse no necesita liberar
        // nada: el registro es el mismo. (^-^)
        // [DELTA] (2026-10-29) NO se cachea: el origen del area cambia en runtime (reposicion de
    }

    /** [DELTA] (2026-10-29) Slot de esta seccion en la tabla de su area (-1 si esta fuera). (o_o) */
    public int tableSlot() {
        // [DELTA] (2026-10-29) SE CALCULA, NO SE GUARDA: el origen del area cambia cuando la camara
        // la reposiciona, y un slot cacheado se quedaba obsoleto — dos secciones acababan con el
        // mismo numero (lo cazo el gametest). (x_x)
        if (this.chunkArea == null)
            return -1;

        return this.chunkArea.slotOf(this.xOffset >> 4, this.yOffset >> 4, this.zOffset >> 4);
    }
    /**
     * [DELTA] (2026-10-29) F3/F4: ESPEJO DE LO QUE SE DIBUJA. Copia los cuatro valores del objeto
     * (que sigue siendo el dueno del ARENA) al registro de la tabla de su area. Se llama AL APLICAR
     * la compilacion, nunca al liberar: ahi es donde la version anterior mezclaba contabilidad del
     * arena con lectura de tabla y el mundo salio con sabanas verdes. (x_x)
     */
    public void publishDrawParameters(TerrainRenderType renderType) {
        int slot = tableSlot();

        if (this.chunkArea == null || slot < 0)
            return;

        SectionTable table = this.chunkArea.sectionTable();
        int type = renderType.ordinal();
        DrawBuffers.DrawParameters params = drawParametersArray[type];

        // Se copia la semantica de COMANDO (la misma que escribe el camino de CPU), no los campos
        // crudos: si no, el registro tendria un -1 donde Vulkan espera un indice. (o_o)
        table.setIndexCount(slot, type, params.indexCount());
        table.setInstanceCount(slot, type, params.commandInstanceCount());
        table.setFirstIndex(slot, type, params.commandFirstIndex());
        table.setVertexOffset(slot, type, params.commandVertexOffset());
        table.setFirstInstance(slot, type, params.commandFirstInstance());
        // [DELTA] LUMINA PERF (2026-12-21): el espejo tambien lleva el instante de fade (ms) para que
        // una reconstruccion a mitad de fade no lo pierda. (o_-)
        table.setFadeStartMs(slot, type, fadeStartMs());
        if (params.indexCount() > 0) {
            table.orFlags(slot, type, SectionTable.FLAG_HAS_GEOMETRY);
        } else {
            table.clearFlags(slot, type, SectionTable.FLAG_HAS_GEOMETRY);
        }
    }
    /**
     * [DELTA] (2026-10-29) Marca en la TABLA si la seccion tiene geometria. Es el campo que el cull
     * de computo va a leer (F4) y el que el sistema de LOD del worldgen va a acompanar con
     * FLAG_LOD_COARSE. (o_o)
     */
    public void publishGeometry(boolean hasGeometry) {
        int slot = tableSlot();

        if (this.chunkArea == null || slot < 0)
            return;

        // [DELTA] CULLING 2.0 F3 (2026-12-20): POR TIPO, no solo type=0. El fallo "F4-B borra el
        // opaco" era esta bandera: con uniqueOpaqueLayer el opaco queda en CUTOUT_MIPPED y el
        // kernel lee flags de SU tipo. (o_o)
        SectionTable table = this.chunkArea.sectionTable();
        for (int type = 0; type < TerrainRenderType.VALUES.length; type++) {
            boolean conGeometria = hasGeometry && this.drawParametersArray[type].indexCount() > 0;
            if (conGeometria)
                table.orFlags(slot, type, SectionTable.FLAG_HAS_GEOMETRY);
            else
                table.clearFlags(slot, type, SectionTable.FLAG_HAS_GEOMETRY);
        }
    }

    /**
     * [DELTA] (2026-10-29) INVARIANTE de F3/F4: el espejo de la tabla coincide con el objeto que
     * manda en el arena. Si esto falla, el cull de F4 dibujaria geometria que ya no existe o en la
     * direccion equivocada. Lo consulta el gametest sobre secciones REALES. (o_o)
     */
    public boolean tableMirrorMatches(TerrainRenderType renderType) {
        int slot = tableSlot();

        if (this.chunkArea == null || slot < 0)
            return false;

        SectionTable table = this.chunkArea.sectionTable();
        int type = renderType.ordinal();
        DrawBuffers.DrawParameters params = drawParametersArray[type];

        return table.getIndexCount(slot, type) == params.indexCount()
                && table.getInstanceCount(slot, type) == params.commandInstanceCount()
                && table.getFirstIndex(slot, type) == params.commandFirstIndex()
                && table.getVertexOffset(slot, type) == params.commandVertexOffset()
                && table.getFirstInstance(slot, type) == params.commandFirstInstance();
    }

    public ChunkArea getChunkArea() {
        return this.chunkArea;
    }

    public CompiledSection getCompiledSection() {
        return compileStatus.compiledSection;
    }

    public boolean isCompiled() {
        return this.compileStatus.compiledSection != CompiledSection.UNCOMPILED;
    }

    public void setVisibility(long visibility) {
        this.visibility = visibility;
        syncGraphMirror(); // [DELTA] LUMINA PERF (2026-12-21) (o_-)
    }

    public void setCompletelyEmpty(boolean b) {
        this.completelyEmpty = b;
        syncGraphMirror(); // [DELTA] LUMINA PERF (2026-12-21) (o_-)
    }

    public void setContainsBlockEntities(boolean b) {
        this.containsBlockEntities = b;
        syncGraphMirror(); // [DELTA] LUMINA PERF (2026-12-21) (o_-)
    }

    public void setReflective(boolean b) {
        this.reflective = b;
    }

    public boolean hasReflective() {
        return this.reflective;
    }

    public byte getDirections() {
        return directions;
    }

    public byte getVisibilityDirs() {
        // [DELTA] CULLING 2.0 F1 (2026-12-20): seccion SIN DATO = todas las caras. Una seccion
        // recien reseteada (UNCOMPILED) tiene visibility=0 y era indistinguible de una maciza:
        // el BFS cortaba la traversada y lo de atras desaparecia hasta el rebuild. (o_O)
        if (net.vulkanmod.render.culling.CullFlags.UNKNOWN_OPEN && !this.isCompiled()) {
            return (byte) 0xFF;
        }
        // Nodo inicial (source bit 7): el viejo initFirstNode ensuciaba visibility con filas 6/7.
        // Ahora ese caso se resuelve aqui, sin mutar el dato de la seccion. (o_-)
        if ((this.sourceDirs & 0x80) != 0) {
            return (byte) 0xFF;
        }
        // [DELTA] (2026-10-29) H5: UNION de las conexiones de TODAS las direcciones de entrada, no
        // solo la ultima (`mainDir`). El dato ya estaba en la seccion (el long de 8x8 que produce el
        // VisGraph del mesher) y `sourceDirs` ya acumulaba por donde la alcanzaron; lo que faltaba
        // era consultarlo bien. Tomar una sola direccion INFRAVALORA la visibilidad => secciones que
        // SI se ven por una esquina abierta se descartaban (huecos que aparecen y desaparecen).
        // La union solo puede anadir visibilidad, nunca quitar, asi que no puede abrir huecos. (^-^)
        if (!UNION_VISIBILITY) {
            return (byte) (this.visibility >> (Util.getOppositeDirIdx(this.mainDir) << 3));
        }

        byte dirs = 0;
        int sources = this.sourceDirs & 0xFF;

        for (int dir = 0; dir < 8; dir++) {
            if ((sources & (1 << dir)) == 0)
                continue;

            dirs |= (byte) (this.visibility >>> (Util.getOppositeDirIdx((byte) dir) << 3));
        }

        return dirs;
    }

    /** Kill-switch de H5: con false se vuelve a consultar solo `mainDir`. (o_o) */
    private static final boolean UNION_VISIBILITY =
            Boolean.parseBoolean(System.getProperty("organellium.render.visibilityUnion", "true"));

    public boolean isCompletelyEmpty() {
        return this.completelyEmpty;
    }

    public boolean containsBlockEntities() {
        return this.containsBlockEntities;
    }

    public void updateGlobalBlockEntities(Collection<BlockEntity> fullSet) {
        Set<BlockEntity> addedBlockEntities = Sets.newHashSet(fullSet);
        Set<BlockEntity> removedBlockEntities;
        Set<BlockEntity> sectionSet;
        synchronized (globalBlockEntitiesMap) {
            sectionSet = globalBlockEntitiesMap.get(this);
            if (sectionSet == null) {
                if (fullSet.isEmpty()) {
                    return;
                }

                sectionSet = new ObjectOpenHashSet<>();
                globalBlockEntitiesMap.put(this, sectionSet);
            }
        }

        if (sectionSet.size() != fullSet.size() || !sectionSet.containsAll(fullSet)) {
            removedBlockEntities = Sets.newHashSet(sectionSet);
            addedBlockEntities.removeAll(sectionSet);
            removedBlockEntities.removeAll(fullSet);

            sectionSet.clear();
            sectionSet.addAll(fullSet);

            if (sectionSet.isEmpty()) {
                synchronized (globalBlockEntitiesMap) {
                    globalBlockEntitiesMap.remove(this);
                }
            }

            Minecraft.getInstance().levelRenderer.updateGlobalBlockEntities(removedBlockEntities, addedBlockEntities);
        }
    }

    private void reset() {
        // [DELTA] CULLING 2.0 F2 (2026-12-20): un bump por seccion reseteada CON geometria real,
        // no cinco (uno por tipo) aunque estuviera vacia. (o_-)
        boolean habiaGeometria = this.compileStatus.compiledSection != CompiledSection.UNCOMPILED;
        for (TerrainRenderType r : TerrainRenderType.VALUES) {
            if (this.drawParametersArray[r.ordinal()].indexCount() > 0) {
                habiaGeometria = true;
            }
        }
        this.clearGlobalBlockEntities();
        this.cancelTasks();
        this.compileStatus.compiledSection = CompiledSection.UNCOMPILED;
        this.publishGeometry(false);
        this.dirty = true;
        this.visibility = 0;
        this.completelyEmpty = true;
        syncGraphMirror(); // [DELTA] LUMINA PERF (2026-12-21): estado volatil reseteado. (o_-)

        this.resetDrawParameters();
        if (habiaGeometria) {
            net.vulkanmod.render.chunk.WorldRenderer.bumpGeometryVersion();
        }
        net.vulkanmod.render.culling.CullProbe.reset();
    }

    private void clearGlobalBlockEntities() {
        this.updateGlobalBlockEntities(Set.of());
    }

    private void resetDrawParameters() {
        if (this.chunkArea == null)
            return;

        for (TerrainRenderType r : TerrainRenderType.VALUES) {
            this.getDrawParameters(r).reset(this.chunkArea, r);
        }
    }

    public void setDirty(boolean playerChanged) {
        // [DELTA] (2026-10-29) Paso 6: el cronometro de latencia arranca SOLO al pasar de limpia a
        // sucia. (o_o)
        if (!this.dirty)
            this.dirtySinceNanos = System.nanoTime();

        this.playerChanged = playerChanged || this.dirty && this.playerChanged;
        this.dirty = true;
        syncGraphMirror(); // [DELTA] LUMINA PERF (2026-12-21) (o_-)
        // [DELTA] LUMINA PERF (2026-12-03): el renderer clasico puede no existir si el camino
        // activo es Organellium (`OrganelliumWorldRenderer`). Sin la guarda, marcar una seccion
        // desde el camino nuevo reventaba con NPE. (o_-)
        WorldRenderer worldRenderer = WorldRenderer.getInstance();
        if (worldRenderer != null) {
            worldRenderer.scheduleGraphUpdate();
        }
    }

    /** [DELTA] (2026-10-29) Paso 6: cuando se marco sucia sin haber sido atendida. (μ_μ) */
    public long dirtySinceNanos() {
        return this.dirtySinceNanos;
    }

    public void setCompiledSection(CompiledSection compiledSection) {
        this.compileStatus.compiledSection = compiledSection;
        syncGraphMirror(); // [DELTA] LUMINA PERF (2026-12-21) (o_-)

        // [DELTA] (2026-10-29) F3/F4: la tabla se entera de que hay geometria. (o_o)
        this.publishGeometry(compiledSection != null && !compiledSection.isCompletelyEmpty);
    }

    public boolean setLastFrame(int i) {
        if (this.graphFrame != null) {
            int idx = this.graphIdx;
            boolean alreadySet = this.graphFrame[idx] == i;
            this.graphFrame[idx] = i;
            return alreadySet;
        }
        boolean alreadySet = i == this.lastFrame;
        if (!alreadySet)
            this.lastFrame = i;
        return alreadySet;
    }

    public boolean setLastFrame2(int i) {
        boolean alreadySet = i == this.lastFrame2;
        if (!alreadySet)
            this.lastFrame2 = i;
        return alreadySet;
    }

    public int getLastFrame() {
        if (this.graphFrame != null) {
            return this.graphFrame[this.graphIdx];
        }
        return this.lastFrame;
    }

    static class CompileStatus {
        CompiledSection compiledSection = CompiledSection.UNCOMPILED;
        BuildTask buildTask;
        SortTransparencyTask sortTask;
    }
}
