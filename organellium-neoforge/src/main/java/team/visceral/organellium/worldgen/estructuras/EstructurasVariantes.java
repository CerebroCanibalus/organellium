// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// E1 - TABLA DE VARIANTES DE PLANTILLA: 4 rotaciones x 2 espejos = 8 variantes.
//
// LO QUE ES Y LO QUE NO ES (importante para no mentir):
//   - La transformacion de una POSICION bajo (mirror, rotation) es ARITMETICA, no una
//     tabla: `StructureTemplate.transform` ya lo resuelve. Pretender precomputar un
//     remapeo de bloques por variante seria memoria tirada.
//   - Lo que SI hay que precomputar y no se puede deducir barato en el kernel:
//       1. el TAMANO transformado (w,h,d) de la caja, que es lo que acota el stamp,
//       2. la PARTE LINEAL (que eje fuente alimenta cada eje destino y con que signo),
//          derivada de vanilla transformando los versores unidad.
//   Se deriva TODO llamando al codigo de vanilla, no a una copia mia de la formula:
//   si Mojang cambia el orden de rotacion/espejo, esta tabla se entera sola. (mu_mu)
package team.visceral.organellium.worldgen.estructuras;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

public final class EstructurasVariantes {

    public static final int ROTACIONES = 4;
    public static final int ESPEJOS = 2;
    public static final int VARIANTES = ROTACIONES * ESPEJOS;

    /** Ints por variante: (sx, sy, sz, mapaX, mapaY, mapaZ). */
    public static final int PASO = 6;

    /** Orden de las rotaciones como en `Rotation.values()`. */
    private static final Rotation[] ROTACIONES_VANILLA = {
            Rotation.NONE, Rotation.CLOCKWISE_90, Rotation.CLOCKWISE_180, Rotation.COUNTERCLOCKWISE_90
    };

    /** Orden de los espejos como en `Mirror.values()`. */
    private static final Mirror[] ESPEJOS_VANILLA = {
            Mirror.NONE, Mirror.LEFT_RIGHT
    };

    private EstructurasVariantes() {
    }

    /**
     * @return `VARIANTES * PASO` ints: por variante, el tamano transformado y el mapa
     *         lineal codificado como `(ejeFuente << 1) | signo`. (o_-)
     */
    public static int[] tabla(Vec3i tamano) {
        int[] tabla = new int[VARIANTES * PASO];
        BlockPos cero = BlockPos.ZERO;
        for (int r = 0; r < ROTACIONES; r++) {
            for (int e = 0; e < ESPEJOS; e++) {
                Rotation rotacion = ROTACIONES_VANILLA[r];
                Mirror espejo = ESPEJOS_VANILLA[e];
                int v = (r * ESPEJOS + e) * PASO;

                BlockPos origen = StructureTemplate.transform(cero, espejo, rotacion, cero);
                BlockPos ex = StructureTemplate.transform(new BlockPos(1, 0, 0), espejo, rotacion, cero);
                BlockPos ey = StructureTemplate.transform(new BlockPos(0, 1, 0), espejo, rotacion, cero);
                BlockPos ez = StructureTemplate.transform(new BlockPos(0, 0, 1), espejo, rotacion, cero);

                tabla[v + 3] = codificar(ex.getX() - origen.getX(), ex.getY() - origen.getY(),
                        ex.getZ() - origen.getZ());
                tabla[v + 4] = codificar(ey.getX() - origen.getX(), ey.getY() - origen.getY(),
                        ey.getZ() - origen.getZ());
                tabla[v + 5] = codificar(ez.getX() - origen.getX(), ez.getY() - origen.getY(),
                        ez.getZ() - origen.getZ());

                // Tamano transformado: la caja de los 8 vertices, transformada por vanilla.
                int minX = Integer.MAX_VALUE;
                int minY = Integer.MAX_VALUE;
                int minZ = Integer.MAX_VALUE;
                int maxX = Integer.MIN_VALUE;
                int maxY = Integer.MIN_VALUE;
                int maxZ = Integer.MIN_VALUE;
                for (int i = 0; i < 8; i++) {
                    int px = ((i & 1) == 0) ? 0 : tamano.getX();
                    int py = ((i & 2) == 0) ? 0 : tamano.getY();
                    int pz = ((i & 4) == 0) ? 0 : tamano.getZ();
                    BlockPos t = StructureTemplate.transform(new BlockPos(px, py, pz), espejo, rotacion, cero);
                    minX = Math.min(minX, t.getX());
                    minY = Math.min(minY, t.getY());
                    minZ = Math.min(minZ, t.getZ());
                    maxX = Math.max(maxX, t.getX());
                    maxY = Math.max(maxY, t.getY());
                    maxZ = Math.max(maxZ, t.getZ());
                }
                tabla[v] = Math.abs(maxX - minX);
                tabla[v + 1] = Math.abs(maxY - minY);
                tabla[v + 2] = Math.abs(maxZ - minZ);
            }
        }
        return tabla;
    }

    /** Codifica la imagen de un versor: eje destino (0..2) + signo en el bit bajo. */
    private static int codificar(int x, int y, int z) {
        if (x != 0) {
            return (0 << 1) | (x < 0 ? 1 : 0);
        }
        if (y != 0) {
            return (1 << 1) | (y < 0 ? 1 : 0);
        }
        return (2 << 1) | (z < 0 ? 1 : 0);
    }

    public static int eje(int codigo) {
        return codigo >> 1;
    }

    public static int signo(int codigo) {
        return (codigo & 1) == 0 ? 1 : -1;
    }
}