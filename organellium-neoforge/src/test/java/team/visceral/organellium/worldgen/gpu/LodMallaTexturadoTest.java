// [DELTA] (2026-10-29) - Module: neoforge
//
// EL GATE DE L1.1: EL VERTICE TEXTURIZADO. Aqui se fijan los tres numeros que, si estan mal, no dan
// error: el stride (40 B), el rect del sprite en su sitio del buffer y el tileUV. Un stride mal
// desplaza TODOS los atributos y el LOD sale con colores de otra celda y texturas de otra cara, que
// es indistinguible de "el atlas esta mal".
package team.visceral.organellium.worldgen.gpu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LodMallaTexturadoTest {

    private static final int LUZ = 0xF0;

    /** Resolvedor de mentira: dos rects distintos para poder distinguir arriba de pared. (o_-) */
    private static final LodMalla.ResolutorSprite SPRITES = (material, superior) ->
            superior ? new float[]{0.10f, 0.20f, 0.30f, 0.40f}
                     : new float[]{0.50f, 0.60f, 0.70f, 0.80f};

    private static LodProductor.Rejilla unaCelda(LodProductor.Celda c) {
        return new LodProductor.Rejilla(0, 0, 16, 1, 1, new LodProductor.Celda[]{c});
    }

    private static LodProductor.Celda hierba(int techo) {
        return new LodProductor.Celda(techo, techo, -1, LodMateriales.HIERBA, 0x112233);
    }

    /** El stride es 40 y el vertice lleva los cuatro floats del rect donde dice el contrato. */
    @Test
    void elVerticeTexturizadoLlevaElRectEnSuSitio() {
        var m = LodMalla.construirTexturado(unaCelda(hierba(70)), 10_000, 63, SPRITES);

        assertNotNull(m);
        assertEquals(40, m.bytesVertice(), "16 B del plano + 16 del rect + 8 del tileUV");
        assertEquals(20, m.nVertices(), "4 techo + 4 lados de borde x 4");

        // Vertice 0 = esquina del techo: rect de ARRIBA.
        assertEquals(0.10f, m.vertices().getFloat(16), 1e-6f);
        assertEquals(0.20f, m.vertices().getFloat(20), 1e-6f);
        assertEquals(0.30f, m.vertices().getFloat(24), 1e-6f);
        assertEquals(0.40f, m.vertices().getFloat(28), 1e-6f);

        // Vertice 4 = primera pared: rect de LADO.
        assertEquals(0.50f, m.vertices().getFloat(4 * 40 + 16), 1e-6f);
        assertEquals(0.80f, m.vertices().getFloat(4 * 40 + 28), 1e-6f);
    }

    /**
     * El sombreado por cara es lo que hace que un escalon se vea como un escalon. Sin el, el techo y
     * la pared salen del mismo color y el terreno se lee como una mancha plana.
     */
    @Test
    void laParedSaleMasOscuraQueElTecho() {
        var m = LodMalla.construirTexturado(unaCelda(hierba(70)), 10_000, 63, SPRITES);

        assertNotNull(m);

        int techo = m.vertices().getInt(12);
        int paredX = m.vertices().getInt(4 * 40 + 12);
        int paredZ = m.vertices().getInt(12 * 40 + 12);

        assertEquals((LUZ << 24) | 0x112233, techo, "el techo no se oscurece");
        // [DELTA] (2026-10-30) SE MIDE LA PROPIEDAD, NO EL DECIMAL. Antes esto fijaba 0.60 y 0.80
        // exactos, asi que cualquier ajuste visual (hoy 0.85/0.92, porque con BLOQUE cada escalon
        // emite pared y el terreno salia rayado) ponia el test en rojo aunque el contrato —la pared
        // mas oscura que el techo— siguiera cumpliendose. Un test que fija el numero de una constante
        // de arte prohibe tocar el arte. (o_-)
        assertTrue((paredX & 0xFFFFFF) < (techo & 0xFFFFFF), "la pared X no puede salir mas clara que el techo");
        assertTrue((paredZ & 0xFFFFFF) < (techo & 0xFFFFFF), "la pared Z no puede salir mas clara que el techo");
        assertTrue((paredX & 0xFFFFFF) < (paredZ & 0xFFFFFF), "la pared X (este/oeste) es la mas oscura");
    }

    /** El alfa (la luz) no se toca: el sombreado es de color, no de iluminacion. */
    @Test
    void elSombreadoNoTocaLaLuz() {
        var m = LodMalla.construirTexturado(unaCelda(hierba(70)), 10_000, 63, SPRITES);

        assertNotNull(m);

        for (int i = 0; i < m.nVertices(); i++) {
            assertEquals(LUZ, (m.vertices().getInt(i * 40 + 12) >>> 24) & 0xFF, "luz del vertice " + i);
        }
    }

    /**
     * El tileUV se mide en TILES y relativo a la base de la rejilla: 0 en la esquina y 16/8 = 2 en la
     * otra. Es lo que decide cuantas repeticiones de textura hay por celda.
     *
     * <p>[DELTA] (2026-10-29) LA V ES NEGATIVA a proposito: en el atlas V=0 es el borde de arriba del
     * sprite y en el mundo +Z es el sur, asi que la V tiene que DECRECER con +Z. Con la V positiva el
     * sprite salia girado 180 grados (la franja de hierba de `grass_block_side` abajo). (o_O)</p>
     */
    @Test
    void elTileUVCuentaRepeticionesDesdeLaBase() {
        var m = LodMalla.construirTexturado(unaCelda(hierba(70)), 10_000, 63, SPRITES);

        assertNotNull(m);

        assertEquals(0.0f, m.vertices().getFloat(32), 1e-6f, "tileU de la esquina");
        assertEquals(2.0f, m.vertices().getFloat(1 * 40 + 32), 1e-6f, "16 bloques / 8 por tile");
        assertEquals(0.0f, m.vertices().getFloat(36), 1e-6f, "tileV de la esquina");
        assertEquals(-2.0f, m.vertices().getFloat(2 * 40 + 36), 1e-6f, "tileV del fondo: NEGATIVA");
    }

    /** Sin resolvedor no se construye: es el respaldo, no un vertice con rect basura. */
    @Test
    void sinResolvedorDevuelveNull() {
        assertNull(LodMalla.construirTexturado(unaCelda(hierba(70)), 10_000, 63, null));
    }

    /** El agua se pinta con su propio sprite, no con el del material del fondo. */
    @Test
    void elAguaUsaSuSpriteAunqueLaCeldaTengaOtroMaterial() {
        var conAgua = new LodProductor.Celda(50, 50, 63, LodMateriales.AGUA, 0x3F76E4);

        var m = LodMalla.construirTexturado(unaCelda(conAgua), 10_000, 63,
                (material, superior) -> new float[]{material / 100.0f, 0f, 0f, 0f});

        assertNotNull(m);
        assertEquals(24, m.nVertices(), "4 techo + 4 lados x 4 + 4 de la lamina");

        // La lamina son los 4 ULTIMOS vertices y pide el material AGUA (0.00), no el de la celda.
        int ultimo = (m.nVertices() - 1) * 40;
        assertEquals(0.0f, m.vertices().getFloat(ultimo + 16), 1e-6f);
    }

    /**
     * [DELTA] (2026-10-29, noche) LA ARISTA COMPARTIDA VALE LA MEDIA, no el borde de una de las dos.
     *
     * <p>Es el gate del suavizado: si la esquina compartida devolviera 60 o 70 en vez de 65, las
     * celdas seguirian siendo placas planas y volveria la piramide de escalones. Y el borde de la
     * rejilla no puede inventarse una celda: solo promedia lo que existe.</p>
     */
    @Test
    void laEsquinaCompartidaValeLaMediaYElBordeNoInventaCeldas() {
        var r = new LodProductor.Rejilla(0, 0, 16, 2, 1, new LodProductor.Celda[]{
                hierba(60), hierba(70)});

        assertEquals(65, LodMalla.alturaEsquina(r, 0, 0, 1, -1), 1e-6,
                "esquina compartida por 60 y 70: media");
        assertEquals(65, LodMalla.alturaEsquina(r, 1, 0, -1, -1), 1e-6,
                "la MISMA esquina vista desde la otra celda: el mismo numero");
        assertEquals(60, LodMalla.alturaEsquina(r, 0, 0, -1, 1), 1e-6,
                "esquina del borde: solo toca la celda 0");
    }

    /** El camino plano sigue intacto: es el respaldo y no se toca al anadir el texturado. */
    @Test
    void elCaminoPlanoSigueSiendoDeDieciseisBytes() {
        var m = LodMalla.construir(unaCelda(hierba(70)), 10_000, 63);

        assertNotNull(m);
        assertEquals(16, m.bytesVertice());
        assertEquals(20, m.nVertices());
    }

    /**
     * [DELTA] (2026-10-30) EL SOMBREADO DEPENDE DE LA PENDIENTE, NO DE LA ALTURA NI DE UN UMBRAL.
     *
     * <p>Es lo que separa una superficie iluminada de un mosaico de facetas. El gate tiene dos
     * partes: (a) en una cuesta los dos lados de la esquina NO valen lo mismo, y el que mira al sol
     * sale mas claro; (b) la MISMA cuesta desplazada 30 bloques arriba da exactamente los mismos
     * factores — si dependiera de la altura absoluta, el terreno tendria bandas horizontales de
     * brillo en vez de relieve.</p>
     */
    @Test
    void elSombreadoDependeDeLaPendienteYNoDeLaAltura() {
        var cuesta = new LodProductor.Rejilla(0, 0, 4, 3, 3, new LodProductor.Celda[]{
                hierba(60), hierba(64), hierba(68),
                hierba(60), hierba(64), hierba(68),
                hierba(60), hierba(64), hierba(68)});

        float alSol = LodMalla.factorLuz(cuesta, 1, 1, -1, -1, 4);
        float aSombra = LodMalla.factorLuz(cuesta, 1, 1, 1, -1, 4);

        assertEquals(0.959f, alSol, 5e-3f, "la esquina que mira al sol");
        assertEquals(0.810f, aSombra, 5e-3f, "la que mira al lado opuesto");
        assertTrue(alSol > aSombra, "la cuesta tiene que sombrearse distinto en cada lado");

        var cuestaAlta = new LodProductor.Rejilla(0, 0, 4, 3, 3, new LodProductor.Celda[]{
                hierba(90), hierba(94), hierba(98),
                hierba(90), hierba(94), hierba(98),
                hierba(90), hierba(94), hierba(98)});

        assertEquals(alSol, LodMalla.factorLuz(cuestaAlta, 1, 1, -1, -1, 4), 1e-6f,
                "la misma cuesta 30 bloques mas arriba: el mismo factor");
    }

    /** Llano: las cuatro esquinas valen lo mismo, o el terreno saldria con facetas. */
    @Test
    void enLlanoLasCuatroEsquinasValenLoMismo() {
        var r = new LodProductor.Rejilla(0, 0, 4, 3, 3, new LodProductor.Celda[]{
                hierba(64), hierba(64), hierba(64),
                hierba(64), hierba(64), hierba(64),
                hierba(64), hierba(64), hierba(64)});

        float a = LodMalla.factorLuz(r, 1, 1, -1, -1, 4);

        assertEquals(a, LodMalla.factorLuz(r, 1, 1, 1, -1, 4), 1e-6f);
        assertEquals(a, LodMalla.factorLuz(r, 1, 1, 1, 1, 4), 1e-6f);
        assertEquals(a, LodMalla.factorLuz(r, 1, 1, -1, 1, 4), 1e-6f);
    }
}
