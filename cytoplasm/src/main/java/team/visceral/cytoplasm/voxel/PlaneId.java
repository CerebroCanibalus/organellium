// [DELTA] Organellium (2026-10-14) - Module: cytoplasm
package team.visceral.cytoplasm.voxel;

/**
 * [Cytoplasm] Identidad de PLANO de una cara de voxel: la fuente de la mascara de AA.
 *
 * <p>Diseno completo: {@code docs/architecture/aa-plane-edge.md}. El shader de terreno
 * escribe, por fragmento, la normal geometrica PLANA de la cara y su constante de plano
 * exacta ({@code dot(worldPos, normal)}). Este codec convierte ese par en una identidad
 * COMPARABLE (eje + clave de plano cuantizada) para que "es el mismo plano" sea una
 * comparacion de enteros y no un umbral calibrado contra el ruido.</p>
 *
 * <p>Por que funciona (lo que el clasificador por profundidad no podia hacer):
 * <ul>
 *   <li>dos caras COPLANARES contiguas (dos tapas de arena al mismo nivel) dan la MISMA
 *       identidad =&gt; cero borde =&gt; la rejilla de bloques desaparece por
 *       construccion, no por umbral;</li>
 *   <li>la constante de plano es exacta y CONSTANTE en toda la cara (worldPos llega a
 *       1/2048 de bloque) =&gt; el ruido de las derivadas del rasterizador se absorbe
 *       cuantizando;</li>
 *   <li>un centinela ({@code (0,0,0,0)}, que es el clear del attachment) significa "sin
 *       informacion de plano" (cielo, entidades, agua, GUI).</li>
 * </ul>
 *
 * <p>NO usa la profundidad en ningun punto: no hay reconstruccion, no hay cuantizacion
 * D24, no hay cap de distancia.</p>
 */
public final class PlaneId {

    private PlaneId() {
    }

    /** Longitud al cuadrado de la normal por debajo de la cual no hay cara (centinela). */
    public static final float NO_INFO_MAX_LEN2 = 0.5f;

    /** Eje X del plano (cara perpendicular a X: lateral este/oeste). */
    public static final int AXIS_X = 0;
    /** Eje Y del plano (cara perpendicular a Y: tapa/piso). */
    public static final int AXIS_Y = 1;
    /** Eje Z del plano (cara perpendicular a Z: lateral norte/sur). */
    public static final int AXIS_Z = 2;
    /** Sin informacion de plano (centinela del attachment). */
    public static final int AXIS_NONE = -1;

    /**
     * Cara NO axis-aligned (hojas y cross-quads, modelos diagonales): TIENE plano, pero su
     * eje no es X/Y/Z. Clase estable propia.
     *
     * <p>Sin esta clase el desempate a 45 grados oscila: la normal de una hoja es
     * (0.707, 0, +-0.707) y el ruido de las derivadas del rasterizador hace que a veces
     * gane X y a veces Z =&gt; dos pixeles de la MISMA hoja se clasifican con ejes distintos
     * =&gt; bordes falsos dentro de la hoja (medido en cliente: "el pasto a veces azul, a
     * veces rojo"). Con la clase diagonal la comparacion vuelve a ser estable: misma hoja
     * =&gt; misma clase =&gt; se decide por la constante de plano.</p>
     */
    public static final int AXIS_DIAGONAL = 3;

    /**
     * |n_i| minima para aceptar que la cara esta alineada al eje i. Las caras de bloque dan
     * ~1.0 exacto (la normal geometrica es exactamente (+-1,0,0)/(0,+-1,0)/(0,0,+-1)); una
     * cara a 45 grados da 0.707 =&gt; cae en {@link #AXIS_DIAGONAL} con margen de sobra.
     */
    public static final float AXIS_DOMINANCE = 0.9f;

    /**
     * Claves de plano por bloque. 16 = 1/16 de bloque, la unidad de modelo de Minecraft
     * (cercas, losas, muros y antorchas usan offsets de 1/16), asi que una cara
     * sub-bloque cae en una clave DISTINTA de la cara del bloque completo.
     */
    public static final int KEYS_PER_BLOCK = 16;

    /** Hay cara en este fragmento? (la normal geometrica plana tiene longitud ~1). */
    public static boolean hasInfo(float nx, float ny, float nz) {
        return (nx * nx + ny * ny + nz * nz) > NO_INFO_MAX_LEN2;
    }

    /**
     * Eje dominante de la normal geometrica plana.
     *
     * <p>Para caras de bloque es exactamente el eje de la cara. Para hojas y cross-quads
     * (normal diagonal a 45 grados) devuelve {@link #AXIS_DIAGONAL}: una clase ESTABLE, que
     * es lo unico que importa (el mismo criterio a ambos lados de la comparacion). El
     * desempate X &gt; Y &gt; Z solo decide cuando ya hay un eje dominante, asi que el ruido
     * de las derivadas no puede hacer oscilar la clase.</p>
     */
    public static int axisOf(float nx, float ny, float nz) {
        float ax = Math.abs(nx);
        float ay = Math.abs(ny);
        float az = Math.abs(nz);
        if (ax >= ay && ax >= az) {
            return ax >= AXIS_DOMINANCE ? AXIS_X : AXIS_DIAGONAL;
        }
        if (ay >= az) {
            return ay >= AXIS_DOMINANCE ? AXIS_Y : AXIS_DIAGONAL;
        }
        return az >= AXIS_DOMINANCE ? AXIS_Z : AXIS_DIAGONAL;
    }

    /**
     * Clave de plano: la constante de plano cuantizada a 1/16 de bloque.
     *
     * <p>Enteros hasta 2048 son exactos en half float y el rango de {@code y} de
     * Minecraft es [-64, 320], asi que las caras de bloque caen en claves ENTERAS
     * exactas. La cuantizacion tambien absorbe el ruido de las derivadas: dos caras
     * coplanares cuyas constantes difieren en 1e-6 dan la MISMA clave.</p>
     */
    public static int planeKey(float planeConstant) {
        return Math.round(planeConstant * KEYS_PER_BLOCK);
    }

    /** Delta de plano entre dos claves, en BLOQUES (magnitud, sin signo). */
    public static float keyDeltaBlocks(int keyA, int keyB) {
        return Math.abs(keyA - keyB) / (float) KEYS_PER_BLOCK;
    }

    /**
     * Identidad de una cara: eje + clave de plano. {@code axis == AXIS_NONE} significa
     * "sin informacion" (centinela).
     *
     * <p>Inmutable y sin comportamiento: es un valor, para que la politica de borde sea
     * una funcion pura y testeable sin GPU.</p>
     */
    public record Face(int axis, int planeKey) {

        /** Cara sin informacion de plano (cielo, entidad, agua, GUI). */
        public static final Face NONE = new Face(AXIS_NONE, 0);

        /**
         * Construye la identidad desde lo que escribe el shader de terreno:
         * {@code vec4(nx, ny, nz, dot(worldPos, normal))}.
         */
        public static Face of(float nx, float ny, float nz, float planeConstant) {
            if (!PlaneId.hasInfo(nx, ny, nz)) {
                return NONE;
            }
            return new Face(axisOf(nx, ny, nz), PlaneId.planeKey(planeConstant));
        }

        public boolean hasInfo() {
            return axis != AXIS_NONE;
        }
    }
}
