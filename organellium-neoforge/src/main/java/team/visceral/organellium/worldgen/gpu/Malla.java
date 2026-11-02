// [DELTA] (2026-11-01) - Module: neoforge
//
// LA MALLA DE LOD, EN SU PROPIO FICHERO.
//
// POR QUE EXISTE: el record vivia DENTRO de `LodMalla` (el mesher de ALTURAS), y el camino NUEVO
// (`MallaAlmacen`, el mesher de VOXELS) lo construye en seis sitios. Al borrar el LOD de alturas
// (A3 cerrado, A5 medido y verde) el record se habria ido con el y se habria llevado el camino
// nuevo. Se extrae ANTES del borrado: lo que se va es el mesher viejo, no el contrato.
package team.visceral.organellium.worldgen.gpu;

import java.nio.ByteBuffer;

/**
 * Una malla de LOD lista para subir: los dos buffers y sus cuentas. Ver la cabecera del fichero.
 *
 * <p>El record NO sabe de donde sale la geometria: la produce `MallaAlmacen` (voxels) o, hasta su
 * retirada, `LodMalla` (alturas). Por eso vive aparte de los dos. (o_-)</p>
 */
public record Malla(ByteBuffer vertices, ByteBuffer indices,
                    int nVertices, int nIndices, int celdas, int bytesVertice) {

    /** [DELTA] (2026-11-01) 16 B por vertice: el camino PLANO (color por bloque, sin textura). (o_-) */
    public static final int BYTES_VERTICE = 16;

    /** [DELTA] (2026-11-01) 40 B por vertice: el camino TEXTURIZADO del mesher viejo. (o_-) */
    public static final int BYTES_VERTICE_TEXTURIZADO = 40;

    /** Constructor del camino plano, que es el que usan los tests. */
    public Malla(ByteBuffer vertices, ByteBuffer indices, int nVertices, int nIndices, int celdas) {
        this(vertices, indices, nVertices, nIndices, celdas, BYTES_VERTICE);
    }

    public long bytes() {
        return (long) this.nVertices * this.bytesVertice + (long) this.nIndices * 4L;
    }
}
