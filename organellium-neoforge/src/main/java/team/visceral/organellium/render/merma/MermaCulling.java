// [DELTA] MERMA (2026-12-23) - Module: neoforge
//
// CULLING CPU DE LAS TESELAS DE MERMA CON EL MISMO CONVENIO QUE EL KERNEL DE LA GPU
// (`lod_cull.csh` / `LodCulling`): mismas seis caras del frustum (z en [0,1]) y mismo test de
// caja por vertice de soporte. Se usa para no gastar un `drawLodCell` por tesela que la GPU
// tiraria de todos modos; la GPU sigue cullando oclusion con Hi-Z y publica la cobertura real
// por clave de tesela (`CalderaBridge.coverageKeys/coverageAreas`). (o_-)
package team.visceral.organellium.render.merma;

public final class MermaCulling {

    private MermaCulling() {
    }

    /**
     * true si la caja [minX..maxX, minY..maxY, minZ..maxZ] toca el frustum de `mvp`
     * (matriz columna-mayor, 16 floats, la MISMA que usa `lod_cull.csh`). (o_-)
     */
    public static boolean visible(float[] mvp, float minX, float minY, float minZ,
                                  float maxX, float maxY, float maxZ) {
        // filas de la matriz (columna mayor: m[col * 4 + fila]). (o_-)
        float r00 = mvp[0];
        float r01 = mvp[4];
        float r02 = mvp[8];
        float r03 = mvp[12];
        float r10 = mvp[1];
        float r11 = mvp[5];
        float r12 = mvp[9];
        float r13 = mvp[13];
        float r20 = mvp[2];
        float r21 = mvp[6];
        float r22 = mvp[10];
        float r23 = mvp[14];
        float r30 = mvp[3];
        float r31 = mvp[7];
        float r32 = mvp[11];
        float r33 = mvp[15];
        // seis planos: derecha, izquierda, arriba, abajo, cerca, lejos. (o_-)
        if (!plano(r30 + r00, r31 + r01, r32 + r02, r33 + r03,
                minX, minY, minZ, maxX, maxY, maxZ)) {
            return false;
        }
        if (!plano(r30 - r00, r31 - r01, r32 - r02, r33 - r03,
                minX, minY, minZ, maxX, maxY, maxZ)) {
            return false;
        }
        if (!plano(r30 + r10, r31 + r11, r32 + r12, r33 + r13,
                minX, minY, minZ, maxX, maxY, maxZ)) {
            return false;
        }
        if (!plano(r30 - r10, r31 - r11, r32 - r12, r33 - r13,
                minX, minY, minZ, maxX, maxY, maxZ)) {
            return false;
        }
        if (!plano(r20, r21, r22, r23, minX, minY, minZ, maxX, maxY, maxZ)) {
            return false;
        }
        return plano(r30 - r20, r31 - r21, r32 - r22, r33 - r23,
                minX, minY, minZ, maxX, maxY, maxZ); // (o_-)
    }

    private static boolean plano(float a, float b, float c, float d,
                                 float minX, float minY, float minZ,
                                 float maxX, float maxY, float maxZ) {
        float sx = a >= 0.0f ? maxX : minX;
        float sy = b >= 0.0f ? maxY : minY;
        float sz = c >= 0.0f ? maxZ : minZ;
        return a * sx + b * sy + c * sz + d >= 0.0f; // (o_-)
    }
}
