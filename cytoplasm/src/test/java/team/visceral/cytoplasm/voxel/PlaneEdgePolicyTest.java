package team.visceral.cytoplasm.voxel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests de la politica de borde por identidad de plano
 * (docs/architecture/aa-plane-edge.md, seccion 5).
 *
 * <p>Cubre los casos que el clasificador por profundidad NO podia resolver: la costura
 * coplanar (que dibujaba la rejilla) y el escalon lejano (que se aliasaba).</p>
 */
class PlaneEdgePolicyTest {

    private static final float TH = PlaneEdgePolicy.DEFAULT_STEP_THRESHOLD_BLOCKS;

    private static PlaneId.Face tapa(float y) {
        return PlaneId.Face.of(0f, 1f, 0f, y);
    }

    private static PlaneId.Face lateral(float x) {
        return PlaneId.Face.of(1f, 0f, 0f, x);
    }

    private static boolean aa(PlaneId.Face center, PlaneId.Face neighbor, float threshold) {
        return PlaneEdgePolicy.appliesAA(PlaneEdgePolicy.classify(center, neighbor),
                PlaneEdgePolicy.stepBlocks(center, neighbor), threshold);
    }

    // ---------------- regla de oro: lo coplanar NO es borde ----------------

    @Test
    void dosTapasContiguasAlMismoNivelNoSonBorde() {
        // EL caso que dibujaba la rejilla de bloques: dos tapas de arena adyacentes.
        // Mismo eje, misma constante => misma identidad => cero borde.
        assertEquals(PlaneEdgePolicy.Verdict.COPLANAR, PlaneEdgePolicy.classify(tapa(65f), tapa(65f)));
        assertEquals(0.0f, PlaneEdgePolicy.stepBlocks(tapa(65f), tapa(65f)));
        assertFalse(aa(tapa(65f), tapa(65f), TH));
    }

    @Test
    void elRuidoDelRasterizadorTampocoCreaBorde() {
        // Dos tapas coplanares cuyas constantes difieren por ruido de derivadas deben
        // seguir siendo COPLANARES: si no, la rejilla volveria por la puerta de atras.
        assertEquals(PlaneEdgePolicy.Verdict.COPLANAR,
                PlaneEdgePolicy.classify(tapa(65.0f), tapa(65.0004f)));
        assertFalse(aa(tapa(65.0f), tapa(65.0004f), TH));
    }

    // ---------------- escalones (mismo eje) ----------------

    @Test
    void escalonDeUnBloqueQuedaNitidoConElUmbralPorDefecto() {
        assertEquals(PlaneEdgePolicy.Verdict.STEP, PlaneEdgePolicy.classify(tapa(65f), tapa(64f)));
        assertEquals(1.0f, PlaneEdgePolicy.stepBlocks(tapa(65f), tapa(64f)));
        assertFalse(aa(tapa(65f), tapa(64f), TH));
    }

    @Test
    void escalonDeDosBloquesRecibeAA() {
        assertEquals(PlaneEdgePolicy.Verdict.STEP, PlaneEdgePolicy.classify(tapa(65f), tapa(63f)));
        assertEquals(2.0f, PlaneEdgePolicy.stepBlocks(tapa(65f), tapa(63f)));
        assertTrue(aa(tapa(65f), tapa(63f), TH));
    }

    @Test
    void bajarElUmbralConvierteElEscalonDeUnBloqueEnBorde() {
        // Decision de producto (se mide con el debug de mascara, no se teoriza):
        // con umbral 0.5 el escalon de 1 bloque pasa a recibir AA.
        assertTrue(aa(tapa(65f), tapa(64f), 0.5f));
    }

    @Test
    void losaNoColisionaConLaCaraDelBloque() {
        // La cuantizacion a 1/16 de bloque separa la tapa de una losa (64.5) de la tapa
        // del bloque completo (65.0): 0.5 bloques, por debajo del umbral => nitido.
        assertEquals(PlaneEdgePolicy.Verdict.STEP, PlaneEdgePolicy.classify(tapa(64.5f), tapa(65.0f)));
        assertEquals(0.5f, PlaneEdgePolicy.stepBlocks(tapa(64.5f), tapa(65.0f)));
        assertFalse(aa(tapa(64.5f), tapa(65.0f), TH));
    }

    // ---------------- perpendicular y silueta ----------------

    @Test
    void elBordeTapaLateralQuedaNitidoPorDefecto() {
        // El borde SUPERIOR de CADA escalon de 1 bloque es tapa/lateral: activarlo dibuja
        // las lineas de nivel de la escalera = la rejilla que prohibe la regla de oro.
        // Default de producto: NITIDO (el plano no dice la altura de la cara lateral, asi
        // que un escalon de 1 bloque y un acantilado son indistinguibles por esta via).
        assertEquals(PlaneEdgePolicy.Verdict.PERPENDICULAR,
                PlaneEdgePolicy.classify(tapa(65f), lateral(100f)));
        assertFalse(aa(tapa(65f), lateral(100f), TH));
        // El flag lo activa para el A/B.
        assertTrue(PlaneEdgePolicy.appliesAA(PlaneEdgePolicy.Verdict.PERPENDICULAR, 0f, TH, true));
    }

    @Test
    void terrenoContraCieloEsSiluetaYRecibeAA() {
        assertEquals(PlaneEdgePolicy.Verdict.SILHOUETTE,
                PlaneEdgePolicy.classify(tapa(65f), PlaneId.Face.NONE));
        assertTrue(aa(tapa(65f), PlaneId.Face.NONE, TH));
        // ... y tambien al reves (el pixel de cielo pegado al terreno).
        assertTrue(aa(PlaneId.Face.NONE, tapa(65f), TH));
    }

    @Test
    void cieloContraCieloNoEsBorde() {
        assertEquals(PlaneEdgePolicy.Verdict.UNKNOWN,
                PlaneEdgePolicy.classify(PlaneId.Face.NONE, PlaneId.Face.NONE));
        assertFalse(aa(PlaneId.Face.NONE, PlaneId.Face.NONE, TH));
    }

    // ---------------- exactitud a cualquier distancia ----------------

    @Test
    void laClasificacionNoUsaProfundidadPorLoQueEsIgualDeLejos() {
        // No hay parametro de distancia ni de depth: la misma comparacion vale a 10
        // bloques y a 1000. Y a y=1000 la clave sigue siendo exacta (enteros hasta 2048
        // son exactos en half float, que es lo que escribe el attachment).
        assertEquals(PlaneEdgePolicy.Verdict.COPLANAR,
                PlaneEdgePolicy.classify(tapa(1000f), tapa(1000f)));
        assertEquals(PlaneEdgePolicy.Verdict.STEP,
                PlaneEdgePolicy.classify(tapa(1000f), tapa(1002f)));
        assertEquals(2.0f, PlaneEdgePolicy.stepBlocks(tapa(1000f), tapa(1002f)));
        assertTrue(aa(tapa(1000f), tapa(1002f), TH));
        // Un escalon de 1 bloque a esa altura sigue siendo exacto (no se "pierde").
        assertEquals(1.0f, PlaneEdgePolicy.stepBlocks(tapa(1000f), tapa(1001f)));
    }

    // ---------------- hojas / cross-quads (clase DIAGONAL) ----------------

    @Test
    void dosPixelesDeLaMismaHojaNoSonBorde() {
        // REGRESION del bug medido en cliente: el pasto (cross-quad a 45 grados) parpadeaba
        // entre azul y rojo porque el eje oscilaba entre X y Z. Con la clase DIAGONAL todos
        // los pixeles de la misma hoja dan la MISMA identidad => cero bordes falsos.
        PlaneId.Face hojaA = PlaneId.Face.of(0.7071f, 0f, 0.7071f, 10.0f);
        PlaneId.Face hojaB = PlaneId.Face.of(0.7072f, 0f, 0.7070f, 10.0f);
        assertEquals(PlaneId.AXIS_DIAGONAL, hojaA.axis());
        assertEquals(PlaneId.AXIS_DIAGONAL, hojaB.axis());
        assertEquals(PlaneEdgePolicy.Verdict.COPLANAR, PlaneEdgePolicy.classify(hojaA, hojaB));
        assertFalse(aa(hojaA, hojaB, TH));
    }

    @Test
    void laHojaContraElTerrenoSiEsBorde() {
        // El borde visible de la hoja (contra el suelo) es FOLIAGE: involucra una cara
        // diagonal => SIEMPRE recibe AA (a diferencia del borde tapa/lateral de un escalon).
        PlaneId.Face hoja = PlaneId.Face.of(0.7071f, 0f, 0.7071f, 10.0f);
        assertEquals(PlaneEdgePolicy.Verdict.FOLIAGE,
                PlaneEdgePolicy.classify(hoja, tapa(64f)));
        assertTrue(aa(hoja, tapa(64f), TH));
        assertEquals(PlaneEdgePolicy.Verdict.SILHOUETTE,
                PlaneEdgePolicy.classify(hoja, PlaneId.Face.NONE));
        assertTrue(aa(hoja, PlaneId.Face.NONE, TH));
    }

    @Test
    void conUmbralCeroLaCosturaCoplanarTambienRecibeAA() {
        // A/B de la REGLA DE ORO (espejo del shader: PlaneEdgeParams.y <= 0 => veredicto AA).
        // Con el umbral por defecto la costura coplanar queda NITIDA; con umbral 0 entra al
        // AA. Dos bloques coplanares son casi identicos (promediar es inofensivo) y en las
        // fronteras entre bloques DISTINTOS da la transicion correcta.
        assertEquals(PlaneEdgePolicy.Verdict.COPLANAR, PlaneEdgePolicy.classify(tapa(65f), tapa(65f)));
        assertFalse(PlaneEdgePolicy.appliesAA(PlaneEdgePolicy.Verdict.COPLANAR, 0f, TH));
        assertTrue(PlaneEdgePolicy.appliesAA(PlaneEdgePolicy.Verdict.COPLANAR, 0f, 0f));
    }

    @Test
    void umbralExactoEnElLimiteSeConsideraBorde() {
        // Semantica del >= documentada: un delta exactamente igual al umbral recibe AA.
        assertTrue(aa(tapa(65f), tapa(64f), 1.0f));
    }
}
