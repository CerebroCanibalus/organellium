package team.visceral.organellium.gpu;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoral;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralBigote;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C3 GATE (el coral): <b>EL BIGOTE</b> (la barba de las estructuras) se evalua donde toca.
 *
 * <p>La barba de vanilla es POR CHUNK y es CERO fuera de las cajas de las piezas (con un margen
 * de 12 bloques). El coral la evalua en la CPU (la geometria de las estructuras no es un campo
 * posicional) y la GPU la SUMA. La puerta comprueba dos cosas:
 *
 * <ol>
 *   <li><b>la dispersa == la densa</b>: la evaluacion solo dentro de las cajas tiene que dar
 *       EXACTAMENTE el mismo valor que la de vanilla sobre todo el chunk (si la region se
 *       quedara corta, faltarian bloques).</li>
 *   <li><b>la barba no se sale de su chunk</b>: la granularidad de vanilla (un bloque solo
 *       recibe las piezas de SU chunk) se respeta: la influencia que se sale del chunk se
 *       descarta (si no, el terreno cerca de las estructuras diferiria de vanilla).</li>
 * </ol>
 */
class BigoteTest {

    @BeforeAll
    static void arrancarVanilla() {
        // La barba de vanilla usa DensityFunctions (que registra codecs en <clinit>) => el
        // arranque de vanilla es obligatorio (el mismo shim que los demas tests del fill).
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** La celda de la prueba: 4x4 chunks (64x64 bloques), 48 celdas verticales de 8. */
    private static OrganelliumCoral.Cell celda() {
        return new OrganelliumCoral.Cell(0, 0, 0, 4, 8, 48);
    }

    private static OrganelliumCoralBigote.Barba barbaConUnaPieza() {
        Beardifier.Rigid rigid = new Beardifier.Rigid(
                new BoundingBox(4, 60, 4, 10, 70, 10), TerrainAdjustment.BEARD_BOX, 0);
        ObjectList<Beardifier.Rigid> piezas = new ObjectArrayList<>();
        piezas.add(rigid);
        ObjectList<JigsawJunction> uniones = new ObjectArrayList<>();
        return new OrganelliumCoralBigote.Barba(
                new Beardifier(piezas.iterator(), uniones.iterator()),
                List.of(rigid), List.of());
    }

    private static OrganelliumCoralBigote.Barba barbaConUnaUnion() {
        JigsawJunction j = new JigsawJunction(6, 64, 6, 0, StructureTemplatePool.Projection.RIGID);
        ObjectList<Beardifier.Rigid> piezas = new ObjectArrayList<>();
        ObjectList<JigsawJunction> uniones = new ObjectArrayList<>();
        uniones.add(j);
        return new OrganelliumCoralBigote.Barba(
                new Beardifier(piezas.iterator(), uniones.iterator()),
                List.of(), List.of(j));
    }

    /** La referencia Densa: la barba de vanilla sobre TODO el chunk (la verdad). */
    private static double[] densa(Beardifier barba, int chunkMinX, int chunkMinZ,
                                  int minY, int maxY) {
        double[] out = new double[16 * 16 * (maxY - minY)];
        int i = 0;
        for (int y = minY; y < maxY; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    out[i++] = barba.compute(new DensityFunction.SinglePointContext(
                            chunkMinX + x, y, chunkMinZ + z));
                }
            }
        }
        return out;
    }

    @Test
    void laBarbaDispersaEsLaDensa() {
        OrganelliumCoral.Cell cell = celda();
        int minY = cell.minYCell() * cell.cellH();
        int maxY = minY + cell.blocksY();
        OrganelliumCoralBigote.Barba barba = barbaConUnaPieza();
        float[] out = new float[cell.nBlocks()];
        OrganelliumCoralBigote.evaluar(cell, barba, 0, 0, minY, maxY, out);

        double[] ref = densa(barba.beardifier(), 0, 0, minY, maxY);
        int i = 0;
        int noZeros = 0;
        for (int y = minY; y < maxY; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int idx = x + cell.blocksX() * ((y - minY) + cell.blocksY() * z);
                    assertEquals((float) ref[i], out[idx], 0.0f,
                            "la barba dispersa != la densa en (" + x + "," + y + "," + z + ")");
                    if (ref[i] != 0.0) {
                        noZeros++;
                    }
                    i++;
                }
            }
        }
        assertTrue(noZeros > 0, "la prueba no sirve: la barba de la pieza no aporta nada");
    }

    @Test
    void laBarbaDeLasUnionesTambienSeEvalua() {
        OrganelliumCoral.Cell cell = celda();
        int minY = cell.minYCell() * cell.cellH();
        int maxY = minY + cell.blocksY();
        OrganelliumCoralBigote.Barba barba = barbaConUnaUnion();
        float[] out = new float[cell.nBlocks()];
        OrganelliumCoralBigote.evaluar(cell, barba, 0, 0, minY, maxY, out);

        double[] ref = densa(barba.beardifier(), 0, 0, minY, maxY);
        int i = 0;
        int noZeros = 0;
        for (int y = minY; y < maxY; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int idx = x + cell.blocksX() * ((y - minY) + cell.blocksY() * z);
                    assertEquals((float) ref[i], out[idx], 0.0f,
                            "la barba de la union != la densa en (" + x + "," + y + "," + z + ")");
                    if (ref[i] != 0.0) {
                        noZeros++;
                    }
                    i++;
                }
            }
        }
        assertTrue(noZeros > 0, "la prueba no sirve: la union no aporta nada");
    }

    @Test
    void laBarbaNoSeSaleDeSuChunk() {
        OrganelliumCoral.Cell cell = celda();
        int minY = cell.minYCell() * cell.cellH();
        int maxY = minY + cell.blocksY();
        OrganelliumCoralBigote.Barba barba = barbaConUnaPieza();
        float[] out = new float[cell.nBlocks()];
        OrganelliumCoralBigote.evaluar(cell, barba, 0, 0, minY, maxY, out);

        // El chunk vecino (x >= 16) NO puede tener barba: la granularidad de vanilla es por chunk
        // (la pieza vive en el chunk 0; su influencia se corta en la frontera).
        int fuera = 0;
        for (int y = minY; y < maxY; y++) {
            for (int z = 0; z < cell.blocksZ(); z++) {
                for (int x = 16; x < cell.blocksX(); x++) {
                    int idx = x + cell.blocksX() * ((y - minY) + cell.blocksY() * z);
                    if (out[idx] != 0.0f) {
                        fuera++;
                    }
                }
            }
        }
        assertEquals(0, fuera,
                "la barba se salio de su chunk: la granularidad de vanilla es POR CHUNK");
    }

    @Test
    void sinPiezasNoHayBarba() {
        // El caso comun: sin estructuras cerca, la lista de piezas esta vacia => el camino de
        // produccion devuelve null (=> no se sube una correccion de ceros a la GPU).
        ObjectList<Beardifier.Rigid> piezas = new ObjectArrayList<>();
        ObjectList<JigsawJunction> uniones = new ObjectArrayList<>();
        OrganelliumCoralBigote.Barba vacia = new OrganelliumCoralBigote.Barba(
                new Beardifier(piezas.iterator(), uniones.iterator()), List.of(), List.of());
        assertTrue(vacia.piezas().isEmpty() && vacia.uniones().isEmpty(),
                "una barba sin piezas tiene que parecer vacia (si no, se sube una correccion de ceros)");
    }
}
