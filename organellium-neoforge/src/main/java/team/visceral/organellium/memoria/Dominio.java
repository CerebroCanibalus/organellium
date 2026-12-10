// [DELTA] MEMORIA (2026-12-10) - QUIEN ES EL DUENO DE UNA MEMORIA.
//
// POR QUE POR DUENO Y NO POR CLASE: la pregunta util no es "cuantos arrays hay" sino "que sistema
// paga". Un dominio agrupa sumideros que se arreglan juntos: si el campo de LUMINA se lleva 700 MB,
// el arreglo es del campo (formato, residencia, caja), no de cada imagen por separado. (o_-)
//
// ASCII puro.
package team.visceral.organellium.memoria;

/**
 * [DELTA] MEMORIA (2026-12-10) El subsistema que paga una memoria. (o_-)
 */
public enum Dominio {

    /** Lo que el propio JVM y sus mecanismos ya ocupan (pools, buffers, RSS). (o_-) */
    JVM,
    /** El campo de luz de LUMINA: atlas, sombra, grilla, emisores, albedo. (o_-) */
    LUMINA,
    /** El almacen de secciones del LOD. (o_-) */
    LOD,
    /** Los datos de render de chunks y su presupuesto. (o_-) */
    CHUNKS,
    /** Buffers de subida (staging, carrusel). (o_-) */
    STAGING,
    /** El mundo: chunks cargados, worldgen, regiones. (o_-) */
    MUNDO,
    /** El mesher y sus buffers intermedias. (o_-) */
    MESH,
    /** Texturas, atlas de bloques y mipmaps. (o_-) */
    TEXTURAS,
    /** El vendor de Vulkan (framebuffers, swapchain, profundidad). (o_-) */
    VENDOR,
    /** Lo que no tiene dueno claro todavia: mejor declarado que inventado. (o_-) */
    OTRO
}
