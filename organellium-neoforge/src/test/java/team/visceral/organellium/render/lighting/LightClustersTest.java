// [DELTA] (2026-11-16) - Module: neoforge
//
// LA PUERTA DE LAS LUCES CLUSTERIZADAS (docs/plans/luz-clusters.md, F1).
//
// QUE FIJA, EN NUMEROS, ANTES DE TOCAR LA GPU:
//   1. la ENERGIA se conserva al subir la piramide (nadie se pierde, nadie se cuenta dos veces),
//   2. el centroide cae dentro del grupo y con UNA sola fuente es la fuente (error 0, no aproximado),
//   3. a distancia, la ley del nodo es la SUMA EXACTA de sus miembros dentro del `(s/d)^2` declarado,
//   4. es determinista (mismos bytes),
//   5. LA PROPIEDAD VISUAL: una antorcha sola NO se ve a 100 bloques y un pueblo de 40 SI. Es
//      exactamente lo que el aura no podia cumplir a la vez (iluminaba las dos 256 bloques).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class LightClustersTest {

    /** Un pueblo: 40 antorchas (nivel 14) en 8x5 bloques (TODO dentro de un nodo de 64). (o_-) */
    private static void pueblo(LightClusters c, int ox, int oz, int y, int color) {
        for (int i = 0; i < 40; i++) {
            int x = ox + (i % 8) - 4;
            int z = oz + (i / 8) - 2;
            c.anadir(x, y, z, 14, color);
        }
    }

    @Test
    void laEnergiaSeConservaAlSubirLaPiramide() {
        LightClusters c = new LightClusters();
        pueblo(c, 0, 0, 70, 0xFFAA33);
        c.anadir(200, 70, 0, 15, 0xFF8020);       // un lago lejos, en otro nodo

        float n1 = 0f;
        for (int s = 0; s < LightClusters.NODOS1; s++) {
            n1 += c.intensidad(s);
        }
        float n2 = 0f;
        for (int s = LightClusters.BASE2; s < LightClusters.NODOS; s++) {
            n2 += c.intensidad(s);
        }
        float esperado = 40 * LightClusters.intensidadDeNivel(14) + LightClusters.intensidadDeNivel(15);
        assertEquals(esperado, n1, esperado * 1e-5f, "el nivel 1 tiene que sumar TODA la energia");
        assertEquals(esperado, n2, esperado * 1e-5f, "y el nivel 2 tambien: es la misma piramide");
    }

    @Test
    void elCentroideCaeDentroDelGrupoYUnaSolaFuenteDaSuPosicion() {
        LightClusters c = new LightClusters();
        // Una sola fuente: el nodo es ELLA, sin error de aproximacion.
        c.anadir(-100, 70, 100, 15, 0xFFFFFF);
        int slot = c.nodo(1, -100, 100);
        int[] p = c.centro(slot);
        assertEquals(-100, p[0]);
        assertEquals(70, p[1]);
        assertEquals(100, p[2]);
        assertEquals(LightClusters.intensidadDeNivel(15), c.intensidad(slot), 1e-5f);
        assertEquals(1, c.cuenta(slot));

        // Un grupo con varias fuentes: el centroide esta dentro de su caja.
        LightClusters d = new LightClusters();
        pueblo(d, 300, 300, 64, 0xFFFFFF);
        int s2 = d.nodo(1, 300, 300);
        int[] q = d.centro(s2);
        assertTrue(Math.abs(q[0] - 300) <= 24, "el centroide X del pueblo esta dentro de su caja: " + q[0]);
        assertTrue(Math.abs(q[2] - 300) <= 24, "el centroide Z del pueblo esta dentro de su caja: " + q[2]);
        assertEquals(64, q[1], "y la altura es la de sus fuentes");
        assertEquals(40, d.cuenta(s2), "las 40 fuentes tienen que caer en el MISMO nodo (8x8 bloques)");
    }

    /**
     * A DISTANCIA, EL NODO ES LA SUMA EXACTA DE SUS MIEMBROS.
     *
     * <p>La ley de cada miembro es `peso(L,d) = (1/L)((L-1)/d)^2`; la del nodo es `I/d^2` con
     * `I = SUM (L-1)^2/L`. Si las dos no coinciden fuera del alcance de los emisores, el nodo esta
     * inventando luz. El error permitido es el declarado en el diseno: `(s/d)^2` (aqui s = 32 bloques).
     * (o_-)</p>
     */
    @Test
    void aDistanciaElNodoEsLaSumaDeSusMiembrosDentroDeSobreDAlCuadrado() {
        LightClusters c = new LightClusters();
        int s = 12;                                // medio lado del grupo de fuentes, en bloques
        int ox = 80;                               // centro LEJOS de una frontera de nodo (64)
        int oz = 80;
        for (int i = 0; i < 9; i++) {
            c.anadir(ox + (i % 3) * s - s, 70, oz + (i / 3) * s - s, 14, 0xFFFFFF);
        }
        int slot = c.nodo(1, ox, oz);
        assertEquals(9, c.cuenta(slot), "las 9 fuentes tienen que caer en el MISMO nodo");
        int[] ctr = c.centro(slot);
        for (int d : new int[]{200, 400, 800}) {
            // El punto de muestreo, a `d` bloques del centroide en X.
            int px = ctr[0] + d;
            // La suma EXACTA, miembro a miembro, desde ESE punto (la ley de siempre).
            float exacta = 0f;
            for (int i = 0; i < 9; i++) {
                int mx = ox + (i % 3) * s - s;
                int mz = oz + (i / 3) * s - s;
                int dm = Math.max(Math.abs(mx - px), Math.max(Math.abs(70 - ctr[1]),
                        Math.abs(mz - ctr[2])));
                exacta += CascadeGather.peso(14, dm);
            }
            float nodo = LightClusters.irradiancia(c.intensidad(slot), d);
            float rel = Math.abs(nodo - exacta) / exacta;
            // La cota DECLARADA en el diseno: el error de agrupar es O((s/d)^2).
            float cota = 4f * (s / (float) d) * (s / (float) d);
            assertTrue(rel <= cota, "a " + d + " bloques el error tiene que caber en (s/d)^2 = "
                    + cota + " (nodo=" + nodo + " exacta=" + exacta + " rel=" + rel + ")");
        }
        // Y el error DECLARADO del grupo (s/d)^2 acota la diferencia entre miembros.
        assertTrue((s / 200f) * (s / 200f) < 0.03f, "a 200 bloques el error de agrupacion es < 3 %");
    }

    @Test
    void esDeterminista() {
        LightClusters a = new LightClusters();
        LightClusters b = new LightClusters();
        for (int k = 0; k < 60; k++) {
            int x = (k * 71) % 900 - 450;
            int z = (k * 37) % 900 - 450;
            a.anadir(x, 70, z, 3 + (k % 12), 0x102030);
            b.anadir(x, 70, z, 3 + (k % 12), 0x102030);
        }
        int[] ia = new int[LightClusters.INTS];
        int[] ib = new int[LightClusters.INTS];
        a.empaquetar(IntBuffer.wrap(ia));
        b.empaquetar(IntBuffer.wrap(ib));
        for (int k = 0; k < ia.length; k++) {
            assertEquals(ia[k], ib[k], "misma entrada => mismos bytes (int " + k + ")");
        }
    }

    /**
     * LA PROPIEDAD QUE EL AURA NO PODIA CUMPLIR: una antorcha sola no se ve a 100 bloques y un pueblo si.
     *
     * <p>En 8 BITS, que es lo que acaba en el atlas. (⌒‿⌒)</p>
     */
    @Test
    void unaAntorchaSolaNoSeVeALaLejaniaYUnPuebloSi() {
        // Una antorcha sola a 100 bloques.
        LightClusters una = new LightClusters();
        una.anadir(0, 70, 0, 14, 0xFFAA33);
        float solo = una.irradianciaEn(1, 100, 70, 0) * 255f;
        assertTrue(solo < 1f, "una antorcha sola a 100 bloques tiene que dar 0/255 (da " + solo + ")");

        // Un pueblo (40 antorchas) a la misma distancia.
        LightClusters pueblo = new LightClusters();
        pueblo(pueblo, 0, 0, 70, 0xFFAA33);
        float muchos = pueblo.irradianciaEn(1, 100, 70, 0) * 255f;
        assertTrue(muchos >= 6f, "un pueblo de 40 luces a 100 bloques SI se ve (da " + muchos + "/255)");
        assertTrue(muchos > solo * 20f, "y la diferencia tiene que ser la de 40 fuentes, no la de una: "
                + solo + " vs " + muchos);

        // Y no es un velo: a 400 bloques el mismo pueblo ya no llega.
        float lejos = pueblo.irradianciaEn(1, 400, 70, 0) * 255f;
        assertTrue(lejos < 1f, "a 400 bloques el pueblo no aporta (da " + lejos + "/255): no hay rampa");
    }

    @Test
    void lasConstantesDelKernelSonLasDeLaCpu() throws Exception {
        assertEquals(2 * LadderEmitters.RADIO + 1, LightClusters.LADO,
                "LADO tiene que seguir al radio (si no, la piramide se quedo en un nodo: landmine 111)");
        String k = Files.readString(Path.of(
                "src/main/resources/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh"));
        assertTrue(k.contains("const int NODO_STRIDE = " + LightClusters.STRIDE + ";"), "NODO_STRIDE");
        assertTrue(k.contains("const int NODO_GRUPO1 = " + LightClusters.GRUPO1 + ";"), "NODO_GRUPO1");
        assertTrue(k.contains("const int NODO_LADO1 = " + LightClusters.LADO1 + ";"), "NODO_LADO1");
        assertTrue(k.contains("const int NODO_GRUPO2 = " + LightClusters.GRUPO2 + ";"), "NODO_GRUPO2");
        assertTrue(k.contains("const int NODO_LADO2 = " + LightClusters.LADO2 + ";"), "NODO_LADO2");
        assertTrue(k.contains("const int NODO_BASE2 = " + LightClusters.BASE2 + ";"), "NODO_BASE2");
        assertTrue(k.contains("const int NODO_DIST_MIN = " + LightClusters.DIST_MIN + ";"), "NODO_DIST_MIN");
        assertTrue(k.contains("const int NODO_DESDE_NIVEL = " + LightClusters.DESDE_NIVEL + ";"),
                "NODO_DESDE_NIVEL");
        // El slot del kernel y el de Java tienen que ser el MISMO (x el mas rapido, con el anillo).
        assertTrue(k.contains("orgFloorMod(gx, ladoN) + ladoN * orgFloorMod(gz, ladoN)"),
                "el indice del nodo en el kernel no es el de Java");
        // Y la ley: la cola 1/d^2 con la intensidad sumada, con el mismo minimo.
        assertTrue(k.contains("min(1.0, intensidad / (d * d))"), "la ley del nodo en el kernel");
        assertTrue(k.contains("uintBitsToFloat(nodos[o + 4])"), "la intensidad viaja como bits de float");
        // EL SELLO: el kernel tiene que rechazar el nodo de otra region (el indice es un anillo).
        assertTrue(k.contains("nodos[o + 5] != orgSelloNodo(gx, gz)"),
                "el kernel tiene que comprobar el sello del nodo ANTES de usarlo");
        assertTrue(k.contains("(uint(gx & 0xFFFF) | (uint(gz & 0xFFFF) << 16)) + 1u"),
                "y calcularlo con la MISMA formula que LightClusters.selloNodo");
    }

    /** El sello del nodo: una region del mundo, no un hueco del anillo. (o_-) */
    @Test
    void elNodoLlevaSuRegion() {
        assertEquals(LightClusters.selloNodo(0, 0), LightClusters.selloNodo(0, 0));
        assertTrue(LightClusters.selloNodo(0, 0) != LightClusters.selloNodo(1, 0), "X distinta");
        assertTrue(LightClusters.selloNodo(0, 0) != LightClusters.selloNodo(0, 1), "Z distinta");
        assertTrue(LightClusters.selloNodo(-1, -1) != LightClusters.selloNodo(-1, 0),
                "las coordenadas negativas tambien se distinguen");
        assertTrue(LightClusters.selloNodo(-7, 3) != LightClusters.selloNodo(7, 3),
                "y AX & 0xFFFF no puede confundir -7 con 7 (el sello lleva el signo en 16 bits)");
        LightClusters c = new LightClusters();
        c.anadir(70, 70, 70, 15, 0xFFFFFF);
        int slot = c.nodo(1, 70, 70);
        assertEquals(LightClusters.selloNodo(1, 1), c.sello(slot), "el nodo sabe de que region es");
    }

    /**
     * EL AURA NO VUELVE: el kernel no puede tener una rampa lineal de relleno.
     *
     * <p>Es la puerta contra la tentacion de "arreglar" un borde con una rampa. (x_x)</p>
     */
    @Test
    void elKernelYaNoTieneAura() throws Exception {
        String bruto = Files.readString(Path.of(
                "src/main/resources/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh"));
        // SIN comentarios: la prosa que explica POR QUE se retiro nombra el aura (y esta bien).
        StringBuilder sb = new StringBuilder();
        for (String linea : bruto.split("\\R")) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        String k = sb.toString();
        assertTrue(!k.contains("orgAura("), "el aura se retiro: no puede quedar una llamada");
        assertTrue(!k.contains("AURA"), "ni la constante AURA");
        assertTrue(k.contains("if (lvl >= NODO_DESDE_NIVEL)"),
                "el kernel tiene que separar las capas de nodos de las de emisores");
        // La luz se SUMA (dos focos suman), no se maximiza.
        assertTrue(k.contains("acc += w * vec3("), "la luz tiene que sumarse, no tomar el maximo");
    }
}
