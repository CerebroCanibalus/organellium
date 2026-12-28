// [DELTA] (2026-10-29) - Module: neoforge
package net.vulkanmod.render.chunk.buffer;

import org.lwjgl.system.MemoryUtil;

/**
 * [DELTA] (2026-10-29) F3/F4: LA TABLA DE SECCIONES. Un solo bloque de memoria contigua con un
 * registro de 32 B por (seccion x tipo de render), que es EXACTAMENTE lo que la GPU necesita leer
 * para dibujar sin que la CPU escriba nada por frame.
 *
 * <p><b>Por que existe</b>: hoy los parametros de dibujo viven en objetos ({@code DrawParameters})
 * repartidos por el heap, uno por seccion y por tipo; la CPU los recorre y escribe 20 B de
 * comando indirecto POR SECCION Y POR FRAME. Con la tabla en un bloque contiguo, ese trabajo se
 * hace UNA vez al compilar la seccion y el frame solo sube el rango sucio.</p>
 *
 * <p><b>El slot NO es un contador</b>: es una funcion pura de la posicion dentro del area
 * ({@code x&7 | (z&7)<<3 | (y-minSectionY)<<6}). Eso significa que asignar es gratis, liberar es
 * gratis, no hay free-list, no hay fragmentacion, y una seccion que se reconstruye escribe en el
 * MISMO sitio: no hay "asignador" que pueda olvidarse de liberar. Es el mismo criterio del
 * documento: se rediseña quitando piezas.</p>
 *
 * <p><b>Por que 32 B</b>: los 16 primeros son literalmente un {@code VkDrawIndexedIndirectCommand}
 * (indexCount, firstIndex, vertexOffset, firstInstance/baseInstance), o sea que un rango de la tabla
 * se puede copiar tal cual a un buffer indirecto. Los 16 siguientes son el contrato con el sistema
 * de LOD y con el cull en computo: {@code flags}, {@code lod}, {@code distSq} y un reservado para
 * no romper el layout al crecer.</p>
 *
 * <p><b>Contrato con el LOD del worldgen</b>: quien produzca mallas lejanas escribe su registro con
 * {@link #FLAG_LOD_COARSE} y su {@code lod}; el cull de computo (F4) decide con {@code distSq} y los
 * AABB del area. La tabla NO sabe de donde viene la geometria: solo dice que hay y cuanto.</p>
 */
public final class SectionTable {

    /**
     * [DELTA] (2026-10-29) EL REGISTRO **ES** UN {@code VkDrawIndexedIndirectCommand} EN SUS PRIMEROS
     * 20 BYTES, con el orden EXACTO de Vulkan. No es cosmetico: F4 encadena
     * {@code vkCmdDrawIndexedIndirectCount(..., stride = STRIDE)} apuntando a esta memoria y el driver
     * lee los comandos con ese formato, sin traduccion de nadie. El orden se copio del constructor de
     * comandos que ya existia en {@code DrawBuffers.buildDrawBatchesIndirect}, que es la verdad
     * medida, no de la documentacion. (o_o)
     */
    public static final int STRIDE = 32;

    public static final int OFF_INDEX_COUNT = 0;
    public static final int OFF_INSTANCE_COUNT = 4;
    public static final int OFF_FIRST_INDEX = 8;
    public static final int OFF_VERTEX_OFFSET = 12;
    public static final int OFF_FIRST_INSTANCE = 16;
    /** Los otros 12 B son metadatos: el comando termina en 20. (o_o) */
    public static final int OFF_FLAGS = 20;
    public static final int OFF_LOD = 24;
    public static final int OFF_DIST_SQ = 28;
    /**
     * Hueco de metadatos donde el cull de tabla ({@code terrain_cull.csh}) lee el instante de inicio
     * del fade en milisegundos (uint, word 6 del registro = byte 24). Comparte sitio con {@link #OFF_LOD}
     * porque el LOD de distancia no esta encendido; el kernel lo lee como uint y los metadatos
     * sobreviven a {@link #clearGeometry}. (o_-)
     */
    public static final int OFF_FADE_MS = OFF_LOD;
    /** Bytes del comando; el resto del registro es metadato del cull y del LOD. (o_o) */
    public static final int COMMAND_BYTES = 20;

    /** Hay geometria: el cull puede dibujarla. (^-^) */
    public static final int FLAG_HAS_GEOMETRY = 1;
    /** La malla es de LOD grueso (generada lejos, p.ej. por el sistema del worldgen). (o_o) */
    public static final int FLAG_LOD_COARSE = 1 << 1;
    /** El cull la ha descartado este frame (la escribe la GPU, la lee la CPU si hace falta). (o_o) */
    public static final int FLAG_CULLED = 1 << 2;
    /** La seccion se esta desvaneciendo (fade-in): el draw la necesita separada. (o_o) */
    public static final int FLAG_FADING = 1 << 3;

    /** 8x8 secciones en X/Z: el slot se compone con 3 bits por eje horizontal. (o_o) */
    private static final int AREA_BITS = 3;
    private static final int AREA_MASK = (1 << AREA_BITS) - 1;

    // [DELTA] (2026-10-29) El area se identifica por SU origen en secciones, no por los bits bajos
    // de la posicion: `x & 7` solo coincidia si el origen era multiplo de 8, y de ahi salieron las
    // sabanas verdes (dos secciones escribiendo el mismo registro). (x_x)
    private final long pointer;
    private final int originSecX;
    private final int originSecZ;
    private final int sectionsY;
    private final int minSectionY;
    private final int types;
    private final int slots;

    // [DELTA] (2026-10-29) La tabla vive en RAM y tiene que acabar en VRAM para que el cull de F4 la
    // lea. Subirla entera cada frame serian ~245 KB por area y por frame sin motivo, asi que se
    // sube SOLO cuando cambia. Este flag es lo que lo permite; lo pone cada mutador. (o_o)
    private boolean dirty;

    public SectionTable(int originSecX, int originSecZ, int sectionsY, int minSectionY, int types) {
        if (sectionsY <= 0 || types <= 0)
            throw new IllegalArgumentException("sectionsY/types invalidos: " + sectionsY + "/" + types);

        this.originSecX = originSecX;
        this.originSecZ = originSecZ;
        this.sectionsY = sectionsY;
        this.minSectionY = minSectionY;
        this.types = types;
        this.slots = (1 << (AREA_BITS * 2)) * sectionsY;
        this.pointer = MemoryUtil.nmemCalloc((long) this.slots * types, STRIDE);
    }

    public int slots() {
        return this.slots;
    }

    public int minSectionY() {
        return this.minSectionY;
    }

    /** Cuantos tipos hay por slot: el kernel indexa {@code (slot * tipos + tipo) * 8}. (o_o) */
    public int types() {
        return this.types;
    }

    /**
     * Slot de una seccion dentro de su area. PURA: mismas coordenadas, mismo slot, siempre. Si la
     * seccion cae fuera del area (no deberia) devuelve -1 y el llamante decide. (μ_μ)
     */
    /**
     * [DELTA] (2026-10-29) El slot se calcula con coordenadas RELATIVAS al area, no absolutas: el
     * origen del area CAMBIA en runtime (ChunkArea.setPosition al reposicionar la camara) y guardarlo
     * aqui lo dejaba obsoleto — eso fue lo que cazo el gametest (seccion real sin slot). (x_x)
     */
    public int slotOfRelative(int relX, int relY, int relZ) {
        if (relX < 0 || relX > AREA_MASK || relZ < 0 || relZ > AREA_MASK
                || relY < 0 || relY >= this.sectionsY)
            return -1;

        return relX | (relZ << AREA_BITS) | (relY << (AREA_BITS * 2));
    }

    /** Direccion del registro (slot, tipo). Base del contrato con el SSBO. (o_o) */
    public long addressOf(int slot, int type) {
        return this.pointer + ((long) slot * this.types + type) * STRIDE;
    }

    public int getIndexCount(int slot, int type) {
        return MemoryUtil.memGetInt(addressOf(slot, type) + OFF_INDEX_COUNT);
    }

    public void setIndexCount(int slot, int type, int value) {
        MemoryUtil.memPutInt(addressOf(slot, type) + OFF_INDEX_COUNT, value);
        this.dirty = true;
    }

    public int getFirstIndex(int slot, int type) {
        return MemoryUtil.memGetInt(addressOf(slot, type) + OFF_FIRST_INDEX);
    }

    public void setFirstIndex(int slot, int type, int value) {
        MemoryUtil.memPutInt(addressOf(slot, type) + OFF_FIRST_INDEX, value);
        this.dirty = true;
    }

    public int getVertexOffset(int slot, int type) {
        return MemoryUtil.memGetInt(addressOf(slot, type) + OFF_VERTEX_OFFSET);
    }

    public void setVertexOffset(int slot, int type, int value) {
        MemoryUtil.memPutInt(addressOf(slot, type) + OFF_VERTEX_OFFSET, value);
        this.dirty = true;
    }

    /**
     * [DELTA] (2026-10-29) {@code firstInstance} del comando: ahi va la INSTANCIA BASE (y, en
     * translucido, el alfa de fade en el byte alto). El objeto DrawParameters lo llama
     * {@code baseInstance}; aqui se llama como lo llama Vulkan porque en este fichero manda el
     * comando. (o_o)
     */
    public int getFirstInstance(int slot, int type) {
        return MemoryUtil.memGetInt(addressOf(slot, type) + OFF_FIRST_INSTANCE);
    }

    public void setFirstInstance(int slot, int type, int value) {
        MemoryUtil.memPutInt(addressOf(slot, type) + OFF_FIRST_INSTANCE, value);
        this.dirty = true;
    }

    public int getInstanceCount(int slot, int type) {
        return MemoryUtil.memGetInt(addressOf(slot, type) + OFF_INSTANCE_COUNT);
    }

    public void setInstanceCount(int slot, int type, int value) {
        MemoryUtil.memPutInt(addressOf(slot, type) + OFF_INSTANCE_COUNT, value);
        this.dirty = true;
    }

    public int getFlags(int slot, int type) {
        return MemoryUtil.memGetInt(addressOf(slot, type) + OFF_FLAGS);
    }

    public void setFlags(int slot, int type, int value) {
        MemoryUtil.memPutInt(addressOf(slot, type) + OFF_FLAGS, value);
        this.dirty = true;
    }

    public void orFlags(int slot, int type, int value) {
        long address = addressOf(slot, type) + OFF_FLAGS;
        MemoryUtil.memPutInt(address, MemoryUtil.memGetInt(address) | value);
        this.dirty = true;
    }

    public void clearFlags(int slot, int type, int value) {
        long address = addressOf(slot, type) + OFF_FLAGS;
        MemoryUtil.memPutInt(address, MemoryUtil.memGetInt(address) & ~value);
        this.dirty = true;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21): instante de inicio del fade (ms del reloj, uint). Lo escribe
     * la CPU al compilar y al arrancar el fade; el kernel calcula el alfa con tiempo, asi que no
     * hace falta reescribir la tabla cada frame. (o_-)
     */
    public int getFadeStartMs(int slot, int type) {
        return MemoryUtil.memGetInt(addressOf(slot, type) + OFF_FADE_MS);
    }

    public void setFadeStartMs(int slot, int type, int value) {
        MemoryUtil.memPutInt(addressOf(slot, type) + OFF_FADE_MS, value);
        this.dirty = true;
    }

    public int getLod(int slot, int type) {
        return MemoryUtil.memGetInt(addressOf(slot, type) + OFF_LOD);
    }

    public void setLod(int slot, int type, int value) {
        MemoryUtil.memPutInt(addressOf(slot, type) + OFF_LOD, value);
        this.dirty = true;
    }

    public float getDistSq(int slot, int type) {
        return MemoryUtil.memGetFloat(addressOf(slot, type) + OFF_DIST_SQ);
    }

    public void setDistSq(int slot, int type, float value) {
        MemoryUtil.memPutFloat(addressOf(slot, type) + OFF_DIST_SQ, value);
        this.dirty = true;
    }

    /**
     * [DELTA] (2026-10-29) Deja un COMANDO LEGAL QUE NO DIBUJA (todo a cero), no {@code -1}: en el
     * comando esos campos son SIN SIGNO, asi que {@code -1} seria un primer indice de 4000 millones.
     * Con {@code indexCount = 0} Vulkan no dibuja nada, pero un cull que lea el registro (F4) tiene
     * que encontrar un comando valido y no basura. Los METADATOS (LOD, distSq, banderas) se
     * conservan: el LOD sobrevive a que se caiga la geometria, y eso es lo que el worldgen necesita
     * para seguir sirviendo su malla gruesa. (o_o)
     */
    public void clearGeometry(int slot, int type) {
        long address = addressOf(slot, type);
        MemoryUtil.memPutInt(address + OFF_INDEX_COUNT, 0);
        MemoryUtil.memPutInt(address + OFF_INSTANCE_COUNT, 0);
        MemoryUtil.memPutInt(address + OFF_FIRST_INDEX, 0);
        MemoryUtil.memPutInt(address + OFF_VERTEX_OFFSET, 0);
        MemoryUtil.memPutInt(address + OFF_FLAGS, getFlags(slot, type) & ~FLAG_HAS_GEOMETRY);
        this.dirty = true;
    }

    /** true si algun registro cambio desde la ultima subida al SSBO. (o_o) */
    public boolean isDirty() {
        return this.dirty;
    }

    public void clearDirty() {
        this.dirty = false;
    }

    public long pointer() {
        return this.pointer;
    }

    public int bytes() {
        return this.slots * this.types * STRIDE;
    }

    /** Copia la tabla ENTERA al destino (una subida por cambio de area, no por frame). (^-^) */
    public void writeTo(long dstAddress) {
        MemoryUtil.memCopy(this.pointer, dstAddress, bytes());
    }

    /** Copia un rango de slots (para subidas parciales cuando exista el SSBO). (o_o) */
    public void writeRangeTo(long dstAddress, int firstSlot, int slotCount) {
        long offset = (long) firstSlot * this.types * STRIDE;
        MemoryUtil.memCopy(this.pointer + offset, dstAddress + offset, (long) slotCount * this.types * STRIDE);
    }

    public void free() {
        MemoryUtil.nmemFree(this.pointer);
    }
}
