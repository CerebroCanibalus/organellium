// [DELTA] Organellium (2026-10-22) - Module: neoforge
// PORT A VULKAN del ordenador de translucidos de Embeddium (mismo linaje, LGPL-3.0).
//
// QUE HACE (verdad leida del codigo, no de un blog): clasifica la geometria translucida de una
// seccion en NONE / STATIC / DYNAMIC (TranslucentQuadAnalyzer) para que el re-sort por frame se
// gaste SOLO donde cambia el orden. NONE = todos los quads en el mismo plano (un vaso de agua, un
// panel de cristal) => el plan es el IDENTIDAD y nunca se reordena. STATIC = planos paralelos del
// mismo sentido => se ordena UNA vez durante el mallado (proyeccion sobre la normal compartida) y
// no se vuelve a subir. DYNAMIC = normales distintas (agua + cristal en la misma seccion) => se
// reordena cada vez que la camara se mueve.
//
// OJO (medido en la revision): el index buffer se escribe SIEMPRE, tambien con NONE. El dibujo
// TRANSLUCENT bindea el index buffer del ChunkArea (DrawBuffers.bindBuffers) y un firstIndex == -1
// leeria los indices de OTRA seccion (y si el area entera fuese NONE, seria NPE). Lo que se ahorra
// con NONE/STATIC es el REORDENADO por frame, no el buffer. (o_O)
//
// POR QUE VIVE ACA Y NO EN EL VENDOR: el algoritmo tiene que estar al lado de su gemelo GL
// (ChunkBufferSorter) para que los dos backends no puedan divergir; el vendor (QuadSorter) queda
// como fachada de ~40 lineas y se puede re-mergear desde volcanic-upstream. (o_O)
//
// SIN ALLOCACION POR QUAD: la captura lee la memoria del builder (post-paso) y reusa 4 instancias
// de Vertex. Antes se creaba un Vector3f por quad y se RETENIA en el CompiledSection. (^-^)
package team.visceral.organellium.render.chunk.sorting;

import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.VertexBuilder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.Organellium;
import team.visceral.organellium.render.chunk.TranslucentQuadAnalyzer;
import team.visceral.organellium.render.chunk.vertex.format.ChunkVertexEncoder;

import java.util.BitSet;
import java.util.concurrent.atomic.AtomicLong;

public final class TranslucentSortVulkan {

    /**
     * Perilla de JUGADOR (2026-10-22): con {@code false} el comportamiento es el de ANTES del port
     * (clasificacion apagada => nivel forzado DYNAMIC => todo se reordena por distancia^2, como el
     * vendor). El valor EFECTIVO es el del json del jugador
     * ({@code OrganelliumOptions.performance.useTranslucentQuadAnalyzer}, default ON) y el system
     * property {@code organellium.render.translucency.analyzer} lo PISA (override de desarrollo).
     * Se lee UNA vez, al cargar la clase: cambiarlo exige reiniciar. (o_O)
     */
    private static final boolean ANALYZER = resolveAnalyzerEnabled();

    private static boolean resolveAnalyzerEnabled() {
        final String override = System.getProperty("organellium.render.translucency.analyzer");
        if (override != null) {
            return Boolean.parseBoolean(override);
        }
        // Organellium.options() es el POJO vivo del json del jugador (ya cargado a esta altura: esta
        // clase se toca al construir secciones, mucho despues del arranque). (^-^)
        return Organellium.options().performance.useTranslucentQuadAnalyzer;
    }

    /**
     * Instrumento (APAGADO por defecto, regla: todo lo que baja FPS se avisa antes de encenderlo).
     * Cuenta builds por nivel y saca UNA linea cada {@link #STATS_PERIOD} builds: es lo que el
     * gate G3 lee del log para saber si el trabajo util es el que esperabamos. (o_O)
     */
    private static final boolean STATS =
            Boolean.parseBoolean(System.getProperty("organellium.render.translucency.stats", "false"));
    /**
     * Cada cuantos builds se imprime la linea de estadisticas. Es una PROPIEDAD y no una constante:
     * con un mundo nuevo y radio chico se construyen pocas secciones translucidas y un periodo fijo
     * alto se queda MUDO justo en la corrida de verificacion (medido: 512 no imprimia nada).
     * (o_O)
     */
    private static final int STATS_PERIOD = Math.max(1,
            Integer.getInteger("organellium.render.translucency.stats.period", 64));

    private static final Logger LOGGER = LogManager.getLogger("Organellium/Translucency");

    private static final AtomicLong BUILDS = new AtomicLong();
    private static final AtomicLong COUNT_NONE = new AtomicLong();
    private static final AtomicLong COUNT_STATIC = new AtomicLong();
    private static final AtomicLong COUNT_DYNAMIC = new AtomicLong();

    private final TranslucentQuadAnalyzer analyzer = new TranslucentQuadAnalyzer();

    /** Cuatro vertices reusados: la captura del analizador pide 4 por quad y no queremos allocar. */
    private final ChunkVertexEncoder.Vertex[] quadVertices = new ChunkVertexEncoder.Vertex[4];

    /** Solo con el flag OFF: los centros con la representacion PLANA (sin objetos por quad). */
    private FloatArrayList legacyCenters;

    /** Compartidos por los estados forzados: solo los lee la rama STATIC, que no los toca. */
    private final Vector3f zeroNormal = new Vector3f();
    private final BitSet noSigns = new BitSet();

    public TranslucentSortVulkan() {
        for (int i = 0; i < this.quadVertices.length; i++) {
            this.quadVertices[i] = new ChunkVertexEncoder.Vertex();
        }
    }

    /** Deja el acumulador listo para un build nuevo (los builders se REUSAN entre secciones). */
    public void reset() {
        this.analyzer.clear();

        if (this.legacyCenters != null) {
            this.legacyCenters.clear();
        }
    }

    /**
     * Post-paso sobre la memoria del builder: equivale a lo que el camino GL hace vertice a vertice
     * durante el mallado, pero SIN enganchar ningun emisor de geometria (asi ningun camino de
     * bloques/fluidos puede quedar sin capturar) y sin crear objetos. (^o^)
     *
     * <p>Coordenadas: LOCALES al builder (origen = {@code renderedBufferPointer}); el que ordena
     * resta el origen de la seccion. Si eso se cambia, el orden sale invertido. (o_O)
     */
    public void captureFromBuffer(long bufferPtr, int vertexCount, VertexFormat format) {
        this.reset();

        final int quadCount = vertexCount >> 2;
        if (quadCount <= 0) {
            return;
        }

        final FloatArrayList legacy = ANALYZER ? null : legacyList();

        final int vertexSize = format.getVertexSize();
        final long quadStride = (long) vertexSize << 2;

        final boolean compressed = format == CustomVertexFormat.COMPRESSED_TERRAIN;
        // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): posicion 12 bits c/u (1/128 de bloque). (o_-)
        final boolean v16 = format == CustomVertexFormat.COMPRESSED_TERRAIN16;
        final float inv16 = 1.0f / 128.0f;
        final float invConv = 1.0f / VertexBuilder.CompressedVertexBuilder.POS_CONV_MUL;
        final float convOffset = -VertexBuilder.CompressedVertexBuilder.POS_OFFSET;

        final ChunkVertexEncoder.Vertex[] vertices = this.quadVertices;

        for (int quad = 0; quad < quadCount; quad++) {
            final long quadPtr = bufferPtr + (long) quad * quadStride;

            float sumX = 0.0f;
            float sumY = 0.0f;
            float sumZ = 0.0f;

            for (int v = 0; v < 4; v++) {
                final long ptr = quadPtr + (long) v * vertexSize;

                final float x;
                final float y;
                final float z;

                if (v16) {
                    final int w0 = MemoryUtil.memGetInt(ptr + 0);
                    final int w1 = MemoryUtil.memGetInt(ptr + 4);
                    x = (w0 & 0xFFF) * inv16;
                    y = ((w0 >>> 12) & 0xFFF) * inv16;
                    z = (((w0 >>> 24) & 0xFF) | ((w1 & 0xF) << 8)) * inv16;
                } else if (compressed) {
                    x = MemoryUtil.memGetShort(ptr + 0) * invConv + convOffset;
                    y = MemoryUtil.memGetShort(ptr + 2) * invConv + convOffset;
                    z = MemoryUtil.memGetShort(ptr + 4) * invConv + convOffset;
                } else {
                    x = MemoryUtil.memGetFloat(ptr + 0);
                    y = MemoryUtil.memGetFloat(ptr + 4);
                    z = MemoryUtil.memGetFloat(ptr + 8);
                }

                if (ANALYZER) {
                    final ChunkVertexEncoder.Vertex vertex = vertices[v];
                    vertex.x = x;
                    vertex.y = y;
                    vertex.z = z;
                }

                sumX += x;
                sumY += y;
                sumZ += z;
            }

            if (ANALYZER) {
                // El analizador calcula centro Y normal (necesita los 4 vertices, en orden). (^-^)
                for (int v = 0; v < 4; v++) {
                    this.analyzer.capture(vertices[v]);
                }
            } else if (legacy != null) {
                legacy.add(sumX * 0.25f);
                legacy.add(sumY * 0.25f);
                legacy.add(sumZ * 0.25f);
            }
        }
    }

    /**
     * Cierra la captura y devuelve el estado de orden. Con el flag OFF fuerza DYNAMIC (todo se
     * reordena por distancia^2: el comportamiento del vendor, identico al de antes del port).
     * (o_O)
     */
    public TranslucentQuadAnalyzer.SortState finish() {
        TranslucentQuadAnalyzer.SortState state;

        if (ANALYZER) {
            state = this.analyzer.getSortState();
        } else if (this.legacyCenters == null || this.legacyCenters.isEmpty()) {
            state = TranslucentQuadAnalyzer.SortState.NONE;
        } else {
            state = new TranslucentQuadAnalyzer.SortState(TranslucentQuadAnalyzer.Level.DYNAMIC,
                    this.legacyCenters.toFloatArray(), this.noSigns, this.zeroNormal);
            this.legacyCenters.clear();
        }

        if (STATS) {
            recordStats(state);
        }

        return state;
    }

    private FloatArrayList legacyList() {
        if (this.legacyCenters == null) {
            // 1000 quads esperados (el mismo orden que usa el analizador de Embeddium). (^-^)
            this.legacyCenters = new FloatArrayList(3000);
        }
        return this.legacyCenters;
    }

    private static void recordStats(TranslucentQuadAnalyzer.SortState state) {
        switch (state.level()) {
            case NONE -> COUNT_NONE.incrementAndGet();
            case STATIC -> COUNT_STATIC.incrementAndGet();
            case DYNAMIC -> COUNT_DYNAMIC.incrementAndGet();
        }

        final long builds = BUILDS.incrementAndGet();
        if (builds % STATS_PERIOD != 0) {
            return;
        }

        final long none = COUNT_NONE.get();
        final long stat = COUNT_STATIC.get();
        final long dyn = COUNT_DYNAMIC.get();
        final double total = Math.max(1.0, none + stat + dyn);

        LOGGER.info("[Translucency] builds={} none={} ({}%) static={} ({}%) dynamic={} ({}%)",
                builds,
                none, String.format("%.1f", 100.0 * none / total),
                stat, String.format("%.1f", 100.0 * stat / total),
                dyn, String.format("%.1f", 100.0 * dyn / total));
    }
}
