// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.neoforged.neoforge.common.world.PieceBeardifierModifier;

import java.util.List;

/**
 * [DELTA] EL BIGOTE: la contribution de las estructuras (la "barba") al terreno.
 *
 * <p><b>POR QUE LA CPU Y NO LA GPU</b>: la barba depende de la <b>geometria de las
 * estructuras</b> (las piezas y sus cajas), no de un campo posicional =&gt; no se puede interpolar
 * como la medula (el lattice) ni evaluar en la GPU sin modelar las piezas. Pero su contribucion
 * es <b>CERO fuera de las cajas</b> (con un margen de {@link #RADIO} bloques: el kernel de
 * vanilla) =&gt; la CPU solo evalua DENTRO de esas cajas =&gt; el costo es cero en el caso comun (no
 * hay estructuras cerca) y <b>la GPU no decide nada</b>: la CPU manda la correccion y la GPU la
 * SUMA a la sustancia. (La regla del proyecto: no delegar en la GPU una decision que depende de
 * una estructura discreta.)
 *
 * <p><b>LA GRANO DE VANILLA (importante)</b>: la barba es <b>POR CHUNK</b>
 * ({@code Beardifier.forStructuresInChunk(sm, chunkPos)}) =&gt; un bloque de un chunk solo recibe
 * las piezas de <b>ese</b> chunk, aunque la pieza llegue 24 bloques (una pieza pegada al chunk
 * vecino puede llegar a un chunk a 24 de distancia, y vanilla NO se la aplica). Por eso la
 * celda (4x4 chunks) concatena 16 barbas de chunk, cada una con SU beardifier: si se
 * unificaran, el terreno cerca de las estructuras diferiria de vanilla.
 *
 * <p><b>POR QUE NO HAY AT</b>: las piezas se descubren con la API PUBLICA
 * ({@code StructureManager.startsForStructure} + {@code StructurePiece.getBoundingBox()} +
 * el modificador de NeoForge {@code PieceBeardifierModifier}), copiando la logica de vanilla
 * ({@code Beardifier.forStructuresInChunk}) al pie de la letra. La barba se construye con el
 * constructor publico de {@link Beardifier} y las cajas se guardan en {@link Barba} =&gt; NO hay
 * que tocar los iteradores de vanilla (protected) =&gt; sin AT y sin re-patch del jar de MC.
 */
public final class OrganelliumCoralBigote {

    /** El radio del kernel de la barba (vanilla: {@code Beardifier.BEARD_KERNEL_RADIUS} = 12). */
    public static final int RADIO = 12;

    private OrganelliumCoralBigote() {
    }

    /**
     * [DELTA] La barba de un chunk: la funcion de vanilla (para el valor) y las cajas (para saber
     * DONDE evaluarla: fuera de ellas la contribucion es exactamente cero).
     */
    public record Barba(Beardifier beardifier, List<Beardifier.Rigid> piezas,
                        List<JigsawJunction> uniones) {
    }

    /**
     * [DELTA] (2026-10-26) LA BARBA PENDIENTE DE UNA CELDA.
     *
     * <p>POR QUE EXISTE: la barba solo se puede calcular donde hay {@code StructureManager} (el
     * hilo que llama a `servir`), pero la consume la cadena de la GPU, que corre en otro hilo y no
     * lo tiene. Antes esto se resolvia CEDIENDO el chunk a vanilla (`cederChunk`), y eso dejaba
     * terreno de vanilla pegado a terreno del coral: montanas cortadas a la mitad, escalones en
     * cada chunk con estructura. Ahora la barba se calcula UNA vez por celda, se guarda aqui y la
     * cadena la sube al device; el chunk se sirve igual que los demas. (o_O)
     *
     * <p>MEMORIA: solo las celdas con estructuras (~4 %) y se borra al consumirse. Tope duro por si
     * una celda se cede o no se produce nunca: si crece de 64, se tira entero (peor seria una fuga).
     */
    private static final java.util.Map<Long, java.util.Map<Long, Barba>> ACUM =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** [DELTA] (2026-10-26) Clave de celda comun a los dos lados (chunk >> 2 = celda de 4x4). */
    public static long claveDeChunk(int chunkX, int chunkZ) {
        return (((long) (chunkX >> 2)) << 32) ^ ((chunkZ >> 2) & 0xFFFFFFFFL);
    }

    /** [DELTA] La misma clave desde la celda de geometria (la del lattice). */
    public static long claveDeCelda(OrganelliumCoral.Cell cell) {
        return claveDeChunk(cell.startX() >> 4, cell.startZ() >> 4);
    }

    /**
     * [DELTA] (2026-10-26) ACUMULA LA BARBA DE UN CHUNK (la de SU chunk: la llamada legal).
     *
     * <p>POR QUE ASI Y NO `calcular(cell, sm)`: pedir `startsForStructure` de los 16 chunks de la
     * celda desde el hilo de la GPU GENERA los vecinos que aun no han pasado STRUCTURE_STARTS =>
     * el worker se pide a si mismo chunks que el pool debe generar => DEADLOCK (medido: cliente
     * clavado al 2 %). Aqui cada `servir` aporta SOLO su chunk (exactamente la llamada de vanilla
     * en su propio `fillFromNoise`) y la evaluacion con geometria se hace despues, en `tomar`.
     */
    public static void acumular(long claveCelda, ChunkPos cp, Barba b) {
        if (b == null) {
            return;
        }
        if (ACUM.size() > 64) {
            ACUM.clear();
        }
        ACUM.computeIfAbsent(claveCelda, k -> new java.util.concurrent.ConcurrentHashMap<>())
                .put(cp.toLong(), b);
    }

    /**
     * [DELTA] (2026-10-26) LA BARBA DE LA CELDA, evaluada con geometria (o {@code null}).
     * Consume lo acumulado: cada celda se produce una vez.
     */
    public static float[] tomar(OrganelliumCoral.Cell cell) {
        java.util.Map<Long, Barba> m = ACUM.remove(claveDeCelda(cell));
        if (m == null || m.isEmpty()) {
            return null;
        }
        int blocksX = cell.blocksX();
        int blocksY = cell.blocksY();
        int blocksZ = cell.blocksZ();
        int minY = cell.minYCell() * cell.cellH();
        float[] out = new float[blocksX * blocksY * blocksZ];
        for (java.util.Map.Entry<Long, Barba> e : m.entrySet()) {
            ChunkPos cp = new ChunkPos(e.getKey());
            evaluar(cell, e.getValue(), cp.getMinBlockX(), cp.getMinBlockZ(),
                    minY, minY + blocksY, out);
        }
        return out;
    }

    /**
     * [DELTA] La barba de una celda (una correccion por bloque), o {@code null} si no hay
     * ninguna pieza cerca (el caso comun: entonces no hay nada que subir a la GPU).
     *
     * @param cell la celda (la region del lattice)
     * @param sm   el gestor de estructuras del mundo (el que vanilla usa para la barba)
     */
    public static float[] calcular(OrganelliumCoral.Cell cell, StructureManager sm) {
        int blocksX = cell.blocksX();
        int blocksY = cell.blocksY();
        int blocksZ = cell.blocksZ();
        int minY = cell.minYCell() * cell.cellH();
        int maxY = minY + blocksY;
        float[] out = null;
        int chunks = OrganelliumCoral.Cell.CHUNKS_PER_CELL;
        int baseChunkX = cell.startX() >> 4;
        int baseChunkZ = cell.startZ() >> 4;
        for (int cz = 0; cz < chunks; cz++) {
            for (int cx = 0; cx < chunks; cx++) {
                Barba barba = barbaDelChunk(sm, new ChunkPos(baseChunkX + cx, baseChunkZ + cz));
                if (barba != null) {
                    if (out == null) {
                        out = new float[blocksX * blocksY * blocksZ];
                    }
                    evaluar(cell, barba,
                            cell.startX() + cx * 16, cell.startZ() + cz * 16,
                            minY, maxY, out);
                }
            }
        }
        return out;
    }

    /**
     * [DELTA] La barba de un chunk, o {@code null} si no hay ninguna pieza (el caso comun).
     *
     * <p>COPIA DE LA LOGICA DE VANILLA ({@code Beardifier.forStructuresInChunk}): las piezas
     * cuya caja esta a menos de 12 bloques del chunk, segun el ajuste de terreno de la
     * estructura (y el modificador de NeoForge si la pieza lo trae). Se construyen las mismas
     * cajas y las mismas uniones =&gt; el valor de la barba es EL DE VANILLA (la funcion
     * {@code Beardifier.compute} no se reimplementa: se llama).
     */
    public static Barba barbaDelChunk(StructureManager sm, ChunkPos cp) {
        int minX = cp.getMinBlockX();
        int minZ = cp.getMinBlockZ();
        ObjectList<Beardifier.Rigid> piezas = new ObjectArrayList<>(10);
        ObjectList<JigsawJunction> uniones = new ObjectArrayList<>(32);
        for (StructureStart start : sm.startsForStructure(cp,
                s -> s.terrainAdaptation() != TerrainAdjustment.NONE)) {
            Structure estructura = start.getStructure();
            TerrainAdjustment ajuste = estructura.terrainAdaptation();
            for (StructurePiece piece : start.getPieces()) {
                if (!piece.isCloseToChunk(cp, RADIO)) {
                    continue;
                }
                if (piece instanceof PieceBeardifierModifier mod) {
                    if (mod.getTerrainAdjustment() != TerrainAdjustment.NONE) {
                        piezas.add(new Beardifier.Rigid(mod.getBeardifierBox(),
                                mod.getTerrainAdjustment(), mod.getGroundLevelDelta()));
                    }
                } else if (piece instanceof PoolElementStructurePiece pool) {
                    if (pool.getElement().getProjection() == StructureTemplatePool.Projection.RIGID) {
                        piezas.add(new Beardifier.Rigid(pool.getBoundingBox(),
                                ajuste, pool.getGroundLevelDelta()));
                    }
                    for (JigsawJunction j : pool.getJunctions()) {
                        int x = j.getSourceX();
                        int z = j.getSourceZ();
                        if (x > minX - RADIO && z > minZ - RADIO
                                && x < minX + 15 + RADIO && z < minZ + 15 + RADIO) {
                            uniones.add(j);
                        }
                    }
                } else {
                    piezas.add(new Beardifier.Rigid(piece.getBoundingBox(), ajuste, 0));
                }
            }
        }
        if (piezas.isEmpty() && uniones.isEmpty()) {
            return null;
        }
        return new Barba(new Beardifier(piezas.iterator(), uniones.iterator()),
                List.copyOf(piezas), List.copyOf(uniones));
    }

    /**
     * [DELTA] El nucleo: la barba de <b>un chunk</b>, evaluada SOLO dentro de las cajas de las
     * piezas (y de los cubos de las uniones), y recortada al chunk (la granularidad de vanilla).
     *
     * @param out la correccion por bloque de la celda (se SUMA: se llama una vez por chunk)
     */
    public static void evaluar(OrganelliumCoral.Cell cell, Barba barba,
                                int chunkMinX, int chunkMinZ, int minY, int maxY, float[] out) {
        int blocksX = cell.blocksX();
        int blocksY = cell.blocksY();
        int chunkMaxX = chunkMinX + 15;
        int chunkMaxZ = chunkMinZ + 15;

        for (Beardifier.Rigid rigid : barba.piezas()) {
            BoundingBox box = rigid.box();
            int x0 = Math.max(chunkMinX, box.minX() - RADIO);
            int x1 = Math.min(chunkMaxX, box.maxX() + RADIO);
            int z0 = Math.max(chunkMinZ, box.minZ() - RADIO);
            int z1 = Math.min(chunkMaxZ, box.maxZ() + RADIO);
            int y0 = Math.max(minY, box.minY() - RADIO);
            int y1 = Math.min(maxY - 1, box.maxY() + RADIO);
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        sumar(out, blocksX, blocksY, cell, barba.beardifier(), x, y, z);
                    }
                }
            }
        }

        for (JigsawJunction j : barba.uniones()) {
            int x0 = Math.max(chunkMinX, j.getSourceX() - RADIO);
            int x1 = Math.min(chunkMaxX, j.getSourceX() + RADIO);
            int z0 = Math.max(chunkMinZ, j.getSourceZ() - RADIO);
            int z1 = Math.min(chunkMaxZ, j.getSourceZ() + RADIO);
            int y0 = Math.max(minY, j.getSourceGroundY() - RADIO);
            int y1 = Math.min(maxY - 1, j.getSourceGroundY() + RADIO);
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        sumar(out, blocksX, blocksY, cell, barba.beardifier(), x, y, z);
                    }
                }
            }
        }
    }

    /**
     * [DELTA] La suma de la contribucion de la barba en un bloque (el valor de vanilla, con su
     * propia funcion: {@code Beardifier.compute}).
     */
    private static void sumar(float[] out, int blocksX, int blocksY, OrganelliumCoral.Cell cell,
                               Beardifier barba, int x, int y, int z) {
        double v = barba.compute(new DensityFunction.SinglePointContext(x, y, z));
        if (v == 0.0) {
            return;
        }
        int idx = (x - cell.startX())
                + blocksX * ((y - cell.minYCell() * cell.cellH()) + blocksY * (z - cell.startZ()));
        out[idx] += (float) v;
    }
}
