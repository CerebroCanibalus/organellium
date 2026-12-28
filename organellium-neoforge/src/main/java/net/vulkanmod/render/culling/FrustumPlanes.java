// [DELTA] CULLING 2.0 (2026-12-20) - F0: planos del frustum con la MISMA convencion que los kernels.
package net.vulkanmod.render.culling;

import org.joml.Matrix4f;

/**
 * [DELTA] CULLING 2.0 (2026-12-20) - Extraccion y prueba de planos (Gribb-Hartmann sobre las FILAS
 * de la matriz, igual que `terrain_cull.csh` y `lod_cull.csh`).
 *
 * <p>Una sola fuente para CPU y GPU: si la CPU usara "la version de libro" y el shader otra, los dos
 * numeros no describirian el mismo volumen y el cull tiraria geometria en el borde. (x_x)</p>
 *
 * <p>Coordenadas RELATIVAS A LA CAMARA en los dos lados (el ojo esta en el origen). (o_-)</p>
 */
public final class FrustumPlanes {

    private FrustumPlanes() {
    }

    /**
     * Escribe 24 floats (6 planos x 4) desde una matriz column-major (la de JOML / MappedBuffer).
     * Orden de planos: (r3+r0, r3-r0, r3+r1, r3-r1, r2, r3-r2). (o_o)
     */
    public static void extract(Matrix4f m, float[] out) {
        extract(m.m00(), m.m01(), m.m02(), m.m03(),
                m.m10(), m.m11(), m.m12(), m.m13(),
                m.m20(), m.m21(), m.m22(), m.m23(),
                m.m30(), m.m31(), m.m32(), m.m33(), out);
    }

    /** Igual desde una matriz float[16] column-major (orden de memoria de JOML). (o_-) */
    public static void extract(float[] columnMajor, float[] out) {
        if (columnMajor == null || columnMajor.length < 16) {
            java.util.Arrays.fill(out, 0.0f);
            return;
        }
        // m[col * 4 + row]: fila i = (m[0*4+i], m[1*4+i], m[2*4+i], m[3*4+i]). (o_-)
        extract(columnMajor[0], columnMajor[1], columnMajor[2], columnMajor[3],
                columnMajor[4], columnMajor[5], columnMajor[6], columnMajor[7],
                columnMajor[8], columnMajor[9], columnMajor[10], columnMajor[11],
                columnMajor[12], columnMajor[13], columnMajor[14], columnMajor[15], out);
    }

    private static void extract(float m00, float m01, float m02, float m03,
                                float m10, float m11, float m12, float m13,
                                float m20, float m21, float m22, float m23,
                                float m30, float m31, float m32, float m33, float[] out) {
        // r0 = columna 0 en JOML (m00,m10,m20,m30) = fila 0 de la matriz matematica. (o_o)
        float r0x = m00, r0y = m10, r0z = m20, r0w = m30;
        float r1x = m01, r1y = m11, r1z = m21, r1w = m31;
        float r2x = m02, r2y = m12, r2z = m22, r2w = m32;
        float r3x = m03, r3y = m13, r3z = m23, r3w = m33;

        set(out, 0, r3x + r0x, r3y + r0y, r3z + r0z, r3w + r0w);
        set(out, 1, r3x - r0x, r3y - r0y, r3z - r0z, r3w - r0w);
        set(out, 2, r3x + r1x, r3y + r1y, r3z + r1z, r3w + r1w);
        set(out, 3, r3x - r1x, r3y - r1y, r3z - r1z, r3w - r1w);
        set(out, 4, r2x, r2y, r2z, r2w);
        set(out, 5, r3x - r2x, r3y - r2y, r3z - r2z, r3w - r2w);
    }

    private static void set(float[] out, int plane, float x, float y, float z, float w) {
        int b = plane * 4;
        out[b] = x;
        out[b + 1] = y;
        out[b + 2] = z;
        out[b + 3] = w;
    }

    /**
     * Mismo test que `frustumVisible` del shader: caja RELATIVA a la camara contra los 6 planos.
     * Un plano en cero (sin datos) no descarta nada: desconocido = visible. (o_o)
     */
    public static boolean visible(float[] planes, float minX, float minY, float minZ,
                                  float maxX, float maxY, float maxZ) {
        if (planes == null || planes.length < 24) {
            return true;
        }
        for (int i = 0; i < 6; i++) {
            int b = i * 4;
            float px = planes[b];
            float py = planes[b + 1];
            float pz = planes[b + 2];
            float pw = planes[b + 3];
            float sx = px > 0.0f ? maxX : minX;
            float sy = py > 0.0f ? maxY : minY;
            float sz = pz > 0.0f ? maxZ : minZ;
            if (px * sx + py * sy + pz * sz + pw < 0.0f) {
                return false;
            }
        }
        return true;
    }

    /** Caja de mundo contra planos; el ojo esta en (camX,camY,camZ). (o_-) */
    public static boolean visibleWorld(float[] planes, double camX, double camY, double camZ,
                                       double minX, double minY, double minZ,
                                       double maxX, double maxY, double maxZ) {
        return visible(planes,
                (float) (minX - camX), (float) (minY - camY), (float) (minZ - camZ),
                (float) (maxX - camX), (float) (maxY - camY), (float) (maxZ - camZ));
    }
}
