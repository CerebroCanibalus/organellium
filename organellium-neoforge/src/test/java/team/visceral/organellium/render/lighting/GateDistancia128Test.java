// [DELTA] S5-L128 (2026-11-23): LA META DE LANZAMIENTO, EN UN TEST. (⌒‿⌒)
//
// El requisito del General es que una luz conserve su calidad (oclusion de bloque, color, sombra,
// bloom) a 128 bloques en X, Y y Z. Esa calidad la aporta el VOLUMEN de campo de alta calidad, y el
// shader la entrega con `orgFieldFade`: 1 dentro de la caja, 0 en su borde de 8 bloques, 0 fuera. La
// `autoridad` que pinta el vertice es `nivel/15 * fade`.
//
// ESTE TEST ES EL QUE FALTABA, y se paga caro: con BOX=16 la cuenta daba 120 (X) / 112 (+Y) y la
// calidad a 128 era CERO. Se descubrio con la sonda en el cliente, tras tres corridas leyendo el pixel
// equivocado. Aqui se recorre TODA posicion del jugador dentro de su seccion (local 0..15) y TODA
// posicion del ancla (incluida la que deja la histeresis una seccion atras o adelante) y se exige
// `fade >= 1` a +128 y -128 en los tres ejes. Si alguien baja la caja, esto lo dice en 2 segundos.
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GateDistancia128Test {

    /** El requisito, en bloques. */
    private static final int META = 128;

    /**
     * EL FADE A 128 EN LOS TRES EJES, PARA TODA POSICION DEL JUGADOR.
     *
     * <p>Se usan las funciones DE VERDAD (`anchoredOrigin`, `stickyAnchored`, `ensureAnchor` y
     * `fadeDeCaja`), no una copia de la formula: si el ancla o el fade cambian, el test sigue midiendo
     * el codigo. (o_-)</p>
     */
    @Test
    void laCalidadCompletaLlegaA128EnLosTresEjes() {
        int[] caja = {VoxelOccupancyBuffer.BOX_X, VoxelOccupancyBuffer.BOX_Y,
                VoxelOccupancyBuffer.BOX_Z};
        String[] nombre = {"X", "Y", "Z"};
        int peorMargen = Integer.MAX_VALUE;
        for (int eje = 0; eje < 3; eje++) {
            int n = caja[eje];
            int mitad = n / 2;
            for (int natural = -3; natural <= 3; natural++) {
                // El tramo del ancla es 1 (BOX_STEP): el origen natural es la seccion del jugador.
                int naturalOrg = VoxelOccupancyProbe.anchoredOrigin(natural, n, 1);
                for (int local = 0; local < 16; local++) {
                    int bloque = natural * 16 + local;
                    // LA HISTERESIS puede dejar la caja UNA seccion atras o adelante: se prueban las
                    // tres posiciones previas posibles, que es lo que puede devolver `stickyAnchored`.
                    for (int previo = naturalOrg - 1; previo <= naturalOrg + 1; previo++) {
                        int org = VoxelOccupancyProbe.stickyAnchored(naturalOrg, previo, bloque, n);
                        int indice = natural - org + mitad;
                        if (indice < 0 || indice >= n) {
                            continue;               // esa ancla no se elegiria: el jugador quedaria fuera
                        }
                        for (int signo = -1; signo <= 1; signo += 2) {
                            int punto = bloque + signo * META;
                            float fade = fadeEnEje(eje, org, punto, caja);
                            int margen = margenEnEje(org, n, punto);
                            peorMargen = Math.min(peorMargen, margen);
                            assertTrue(fade >= 1.0f,
                                    "eje " + nombre[eje] + ": a " + (signo * META) + " del jugador en "
                                            + bloque + " (seccion natural " + natural + ", local "
                                            + local + ", ancla " + org + ") el fade es " + fade
                                            + " => la luz NO tendria calidad completa. Hace falta una "
                                            + "caja mayor (media caja * 16 >= " + META
                                            + " + 8 de fade + 15 de seccion).");
                        }
                    }
                }
            }
        }
        // Y el numero que se publica: cuantos bloques sobran en el peor caso (el margen al borde).
        assertTrue(peorMargen >= 8,
                "el peor margen al borde de la caja es " + peorMargen + " bloques: con menos de 8 el "
                        + "fade recorta la autoridad a " + (peorMargen / 8.0f));
        System.out.println("[Gate128] peor margen al borde de la caja: " + peorMargen
                + " bloques (fade = 1,0 con 8; el requisito es 128)");
    }

    /**
     * EL FADE EN UN EJE, con la caja DE VERDAD: se ancla con `ensureAnchor` y se lee con
     * `fadeDeCaja`. Los otros dos ejes se ponen en el CENTRO de la caja para que no sean el limite.
     */
    private static float fadeEnEje(int eje, int orgSeccion, int bloque, int[] caja) {
        int[] org = new int[3];
        int[] pto = new int[3];
        for (int i = 0; i < 3; i++) {
            org[i] = 0;
            // El CENTRO de la caja: `ensureAnchor` deja el origen en `ancla - BOX/2`, asi que el
            // centro en bloques es `(ancla - BOX/2)*16 + BOX*8`. Poner `BOX*16/2` a secas deja el
            // punto EN EL BORDE (y el test acusa un fade 0 que no existe: medido).
            pto[i] = (org[i] - caja[i] / 2) * 16 + caja[i] * 8;
        }
        org[eje] = orgSeccion;
        pto[eje] = bloque;
        VoxelOccupancyBuffer.ensureAnchor(org[0], org[1], org[2]);
        return OrganelliumField.fadeDeCaja(pto[0], pto[1], pto[2]);
    }

    /** Bloques que le sobran al punto hasta el borde de la caja (negativo = fuera). */
    private static int margenEnEje(int orgSeccion, int n, int bloque) {
        int rel = bloque - (orgSeccion - n / 2) * 16;
        return Math.min(rel, n * 16 - rel);
    }

    /**
     * **EL ESPEJO DEL SHADER DICE LO MISMO QUE ESTE.** `orgFieldFade` es otra copia de la formula (el
     * shader no puede llamar a Java); si divergen, este test bendice una caja que el vertice no ve.
     */
    @Test
    void elFadeDelShaderTieneElMismoBordeDeOcho() {
        String glsl = leer("include/organellium_field.glsl");
        assertTrue(glsl.contains("return clamp(edge / 8.0, 0.0, 1.0);"),
                "`orgFieldFade` tiene que seguir siendo `edge / 8`: si cambia el borde, la cuenta de "
                        + "cuanto hay que agrandar la caja para 128 cambia con el");
        assertTrue(glsl.contains("rel.x < 0.0 || rel.y < 0.0 || rel.z < 0.0"),
                "fuera de la caja tiene que devolver 0 (el test de arriba lo asume)");
    }

    private static String leer(String rel) {
        try {
            java.nio.file.Path p = java.nio.file.Paths.get("src/main/resources/assets/vulkanmod/shaders")
                    .resolve(rel);
            return java.nio.file.Files.readString(p);
        } catch (java.io.IOException e) {
            throw new AssertionError("no se pudo leer " + rel, e);
        }
    }

    /** La caja tiene que caber en un `uint` de mascara y no colisionar en el anillo. */
    @Test
    void laCajaNoColisionaEnElAnillo() {
        int n = VoxelOccupancyBuffer.BOX_X;
        assertEquals(VoxelOccupancyBuffer.BOX_Y, n, "la caja es cubica (el anillo lo asume)");
        assertEquals(VoxelOccupancyBuffer.BOX_Z, n, "la caja es cubica (el anillo lo asume)");
        java.util.Set<Integer> slots = new java.util.HashSet<>();
        for (int s = 0; s < n; s++) {
            slots.add(VoxelOccupancyBuffer.ringSlot(100 + s, 200, 300));
        }
        assertEquals(n, slots.size(),
                "el anillo COLISIONA: dos secciones de la caja caen en el mismo slot (con BOX=20 hay "
                        + "que usar modulo, no `& (BOX-1)`)");
    }
}
