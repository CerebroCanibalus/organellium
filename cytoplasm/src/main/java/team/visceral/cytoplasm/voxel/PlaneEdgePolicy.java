// [DELTA] Organellium (2026-10-14) - Module: cytoplasm
package team.visceral.cytoplasm.voxel;

/**
 * [Cytoplasm] Politica de borde para la mascara de AA por identidad de plano
 * ({@link PlaneId}). Decide, comparando el plano de un pixel con el de un vecino, si
 * ahi hay un BORDE GEOMETRICO REAL (al que corresponde AA) o no.
 *
 * <p>Tabla de decision (docs/architecture/aa-plane-edge.md, seccion 5):</p>
 *
 * <pre>
 *   COPLANAR      mismo eje, delta 0     -> NO es borde  -> pixel INTACTO (regla de oro:
 *                                          las costuras coplanares no se aliasean)
 *   STEP          mismo eje, delta &gt; 0   -> borde solo si delta &gt;= umbral
 *   PERPENDICULAR ejes distintos         -> borde real (tapa contra lateral)
 *   SILHOUETTE    uno con info, otro no  -> borde real (terreno contra cielo/entidad)
 *   UNKNOWN       ninguno con info       -> no hay geometria que mezclar
 * </pre>
 *
 * <p>La clasificacion es PURA geometria y NO recibe distancia ni profundidad: por
 * construccion es igual de exacta a 10 bloques que a 1000 (es justo lo que el
 * clasificador por profundidad no podia dar: a distancia los escalones voxel se aliasan
 * y se vuelven indistinguibles de un cumulo real).</p>
 */
public final class PlaneEdgePolicy {

    /** Veredicto de la comparacion entre el plano del pixel y el de un vecino. */
    public enum Verdict {
        /** Ninguno de los dos tiene plano (cielo contra cielo): no hay nada que mezclar. */
        UNKNOWN,
        /** Mismo plano exacto: costura coplanar. NO es un borde real. */
        COPLANAR,
        /** Mismo eje, distinto plano: escalon (de 1, 2, ... bloques). */
        STEP,
        /**
         * Ejes distintos y AMBOS axis-aligned: borde tapa/lateral de un escalon. Tiene el
         * MISMO aspecto con 1 bloque que con un acantilado de 40 (el plano no dice la altura
         * de la cara lateral), asi que por la regla de oro se deja NITIDO por defecto y el
         * flag `perpendicularAA` lo activa.
         */
        PERPENDICULAR,
        /**
         * Ejes distintos con una cara DIAGONAL (hojas/cross-quads): borde real de follaje,
         * SIEMPRE recibe AA. Es lo que separa "el contorno de una hoja" (suavizar) de "el
         * contorno de un escalon" (nitido).
         */
        FOLIAGE,
        /** Uno tiene plano y el otro no: superficie distinta (cielo, entidad, agua). */
        SILHOUETTE
    }

    /**
     * Umbral por defecto, en bloques. Con 1.5 un escalon de 1 bloque queda NITIDO (la
     * regla de oro: los bloques individuales no se aliasean) y uno de 2 o mas recibe AA.
     * Bajarlo a 0.5 convierte el escalon de 1 bloque en borde real: es una decision de
     * PRODUCTO que se mide con el debug de mascara, no se teoriza.
     */
    public static final float DEFAULT_STEP_THRESHOLD_BLOCKS = 1.5f;

    /**
     * Los bordes tapa/lateral (perpendiculares, AMBOS axis-aligned) reciben AA por defecto?
     * NO: el terreno voxel esta LLENO de escalones de 1 bloque y su borde superior es
     * perpendicular, asi que activarlos dibuja las lineas de nivel de la escalera (la
     * "rejilla" que prohibe la regla de oro). El borde de una HOJA tambien es perpendicular
     * pero involucra una cara diagonal: ese va por {@link Verdict#FOLIAGE} y SIEMPRE recibe
     * AA. El flag lo activa para el A/B.
     */
    public static final boolean DEFAULT_PERPENDICULAR_AA = false;

    private PlaneEdgePolicy() {
    }

    /**
     * Clasifica el borde entre el pixel y un vecino, a partir de sus identidades de
     * plano. Version sin allocacion (es la que espeja el shader).
     */
    public static Verdict classify(boolean centerHasInfo, int centerAxis, int centerKey,
                                   boolean neighborHasInfo, int neighborAxis, int neighborKey) {
        if (!centerHasInfo && !neighborHasInfo) {
            return Verdict.UNKNOWN;
        }
        if (centerHasInfo != neighborHasInfo) {
            return Verdict.SILHOUETTE;
        }
        if (centerAxis != neighborAxis) {
            // Mismo criterio que el shader: una cara DIAGONAL en la comparacion = borde de
            // follaje (AA siempre); dos axis-aligned = borde tapa/lateral de un escalon
            // (nitido por defecto, ver DEFAULT_PERPENDICULAR_AA).
            return (centerAxis == PlaneId.AXIS_DIAGONAL || neighborAxis == PlaneId.AXIS_DIAGONAL)
                    ? Verdict.FOLIAGE : Verdict.PERPENDICULAR;
        }
        return centerKey == neighborKey ? Verdict.COPLANAR : Verdict.STEP;
    }

    /** Clasifica el borde entre dos caras. */
    public static Verdict classify(PlaneId.Face center, PlaneId.Face neighbor) {
        return classify(center.hasInfo(), center.axis(), center.planeKey(),
                neighbor.hasInfo(), neighbor.axis(), neighbor.planeKey());
    }

    /**
     * Delta de plano en bloques entre dos caras del MISMO eje (0 si son coplanares).
     * Si los ejes difieren el delta no tiene sentido geometrico (caras perpendiculares):
     * devuelve 0 y el veredicto PERPENDICULAR ya decide por otra via.
     */
    public static float stepBlocks(PlaneId.Face center, PlaneId.Face neighbor) {
        if (!center.hasInfo() || !neighbor.hasInfo() || center.axis() != neighbor.axis()) {
            return 0.0f;
        }
        return PlaneId.keyDeltaBlocks(center.planeKey(), neighbor.planeKey());
    }

    /**
     * Convierte (veredicto, delta) en la respuesta de producto: este pixel recibe AA?
     *
     * <p>{@code perpendicularAA = false} deja los bordes tapa/lateral SIN AA (sirve para
     * A/B: el borde superior de un escalon de 1 bloque es perpendicular, y ahi la regla
     * de oro estricta pediria nitidez).</p>
     */
    public static boolean appliesAA(Verdict verdict, float stepBlocks, float thresholdBlocks,
                                    boolean perpendicularAA) {
        return switch (verdict) {
            case UNKNOWN -> false;
            // [DELTA PlaneEdgeAA 2026-10-14] Con umbral <= 0 la costura COPLANAR tambien
            // entra al AA (espejo exacto del shader: PlaneEdgeParams.y <= 0.0 => veredicto
            // AA). Es el A/B de la REGLA DE ORO, cuya medicion original estaba contaminada
            // por el bug de la muestra 0 (ver docs/architecture/aa-plane-edge.md s.13).
            case COPLANAR -> thresholdBlocks <= 0.0f;
            case STEP -> stepBlocks >= thresholdBlocks;
            case PERPENDICULAR -> perpendicularAA;
            case FOLIAGE, SILHOUETTE -> true;
        };
    }

    /** Igual que {@link #appliesAA} con los bordes perpendiculares en su default de producto. */
    public static boolean appliesAA(Verdict verdict, float stepBlocks, float thresholdBlocks) {
        return appliesAA(verdict, stepBlocks, thresholdBlocks, DEFAULT_PERPENDICULAR_AA);
    }
}
