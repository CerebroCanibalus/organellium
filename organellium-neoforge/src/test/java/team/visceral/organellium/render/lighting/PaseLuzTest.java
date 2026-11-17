// [DELTA] (2026-11-16) - Module: neoforge
//
// LA PUERTA DEL PASE UNICO (docs/plans/luz-clusters.md, F5): el error se mide en 8 BITS y EN LOS BORDES.
//
// POR QUE ASI: las dos quejas del General sobre la version anterior fueron "veo parches" y "peor calidad
// en los BORDES de las luces; no llega bien del todo". Un test que compare el valor medio o que solo
// mire el centro de un charco no ve ninguna de las dos. Aqui:
//
//   1. el error se mide en NIVELES DE 8 BITS (`*255`), que es lo que acaba en el atlas;
//   2. se barre un CAMINO de 1 bloque, asi que un parche o un salto sale como un delta;
//   3. se mide el RADIO DEL BORDE (donde el valor cruza 1/255) contra la fisica exacta: si el borde se
//      mueve, la luz "no llega" o "llega de mas";
//   4. y se cuenta el COSTE, porque un contrato que se cumple a 10.000 visitas por punto no se porta.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PaseLuzTest {

    /** Una antorcha (nivel 14) en el origen. (o_-) */
    private static PaseLuz unaAntorcha() {
        PaseLuz p = new PaseLuz();
        p.anadir(0, 70, 0, 14, 0xFFAA33);
        return p;
    }

    /** Un pueblo: 40 antorchas en 8x5 bloques. (o_-) */
    private static PaseLuz pueblo() {
        PaseLuz p = new PaseLuz();
        for (int i = 0; i < 40; i++) {
            p.anadir((i % 8) - 4, 70, (i / 8) - 2, 14, 0xFFAA33);
        }
        return p;
    }

    /** Un lago de lava: 8x8 bloques de nivel 15 (mucha intensidad en poco espacio). (o_-) */
    private static PaseLuz lago() {
        PaseLuz p = new PaseLuz();
        for (int i = 0; i < 64; i++) {
            p.anadir((i % 8) - 4, 70, (i / 8) - 4, 15, 0xFF8020);
        }
        return p;
    }

    /** El camino de muestreo: 1 bloque a 1 bloque por el eje X, a la altura de las fuentes. (o_-) */
    private static final int PASOS = 600;

    /**
     * EL GATE PRINCIPAL: el error absoluto no pasa de UN NIVEL de 8 bits, en TODO el camino.
     *
     * <p>Es el que contesta a "los bordes se ven peor": si el error cabe en un nivel, no hay borde que
     * se mueva ni charco que se invente. (⌒‿⌒)</p>
     */
    @Test
    void elErrorNuncaPasaDeUnNivelEnOchoBits() {
        PaseLuz[] escenas = {unaAntorcha(), pueblo(), lago()};
        String[] nombres = {"antorcha", "pueblo", "lago"};
        float peorGlobal = 0f;
        for (int e = 0; e < escenas.length; e++) {
            PaseLuz p = escenas[e];
            p.reiniciarCoste();
            float peor = 0f;
            int enPeor = 0;
            for (int x = 1; x <= PASOS; x++) {
                float modelo = p.irradiancia(x, 70, 0);
                float exacta = p.exacta(x, 70, 0);
                float err = Math.abs(modelo - exacta) * 255f;
                if (err > peor) {
                    peor = err;
                    enPeor = x;
                }
            }
            System.out.println("[pase] " + nombres[e] + ": error maximo = "
                    + String.format(java.util.Locale.ROOT, "%.3f", peor) + " niveles (a " + enPeor
                    + " bloques), visitas/punto = "
                    + String.format(java.util.Locale.ROOT, "%.1f", p.visitas() / (float) PASOS));
            peorGlobal = Math.max(peorGlobal, peor);
        }
        assertTrue(peorGlobal <= 1.01f,
                "el error absoluto tiene que caber en UN nivel de 8 bits (peor = " + peorGlobal + ")");
    }

    /**
     * SIN PARCHES: caminar 1 bloque no puede cambiar la luz MAS DE LO QUE LA FISICA CAMBIA.
     *
     * <p>Se compara el SALTO del modelo con el SALTO de la referencia. Un parche es un salto que la
     * fisica no tiene; cerca de una fuente la luz cambia de verdad (0,07 de 0 a 1 bloque) y eso NO es un
     * parche. (x_x)</p>
     */
    @Test
    void caminarUnBloqueNoDaSaltosQueLaFisicaNoDe() {
        PaseLuz[] escenas = {unaAntorcha(), pueblo(), lago()};
        for (PaseLuz p : escenas) {
            float mAnt = p.irradiancia(0, 70, 0);
            float eAnt = p.exacta(0, 70, 0);
            float peor = 0f;
            int enPeor = 0;
            for (int x = 1; x <= PASOS; x++) {
                float m = p.irradiancia(x, 70, 0);
                float e = p.exacta(x, 70, 0);
                float salto = Math.abs((m - mAnt) - (e - eAnt)) * 255f;
                if (salto > peor) {
                    peor = salto;
                    enPeor = x;
                }
                mAnt = m;
                eAnt = e;
            }
            assertTrue(peor <= 1.01f, "el modelo introduce un salto de " + peor
                    + " niveles que la fisica no tiene, al pasar de " + (enPeor - 1) + " a " + enPeor);
        }
    }

    /**
     * EL BORDE DEL CHARCO ESTA DONDE DICE LA FISICA.
     *
     * <p>Se mide el radio donde la luz cruza medio nivel (0,5/255) con el modelo y con la suma exacta.
     * Si el modelo lo mueve mas de 8 bloques, la luz "no llega" o "llega de mas": es la queja del
     * General, medida. (o_-)</p>
     */
    @Test
    void elBordeDelCharcoEstaDondeDiceLaFisica() {
        PaseLuz[] escenas = {unaAntorcha(), pueblo(), lago()};
        String[] nombres = {"antorcha", "pueblo", "lago"};
        for (int e = 0; e < escenas.length; e++) {
            PaseLuz p = escenas[e];
            int bordeModelo = -1;
            int bordeExacto = -1;
            for (int x = 1; x <= 2000; x++) {
                if (bordeModelo < 0 && p.irradiancia(x, 70, 0) * 255f < 0.5f) {
                    bordeModelo = x;
                }
                if (bordeExacto < 0 && p.exacta(x, 70, 0) * 255f < 0.5f) {
                    bordeExacto = x;
                }
                if (bordeModelo > 0 && bordeExacto > 0) {
                    break;
                }
            }
            System.out.println("[pase] borde del " + nombres[e] + ": modelo=" + bordeModelo
                    + " exacto=" + bordeExacto + " bloques");
            assertTrue(bordeModelo > 0 && bordeExacto > 0, "tiene que haber borde");
            assertTrue(Math.abs(bordeModelo - bordeExacto) <= 8,
                    "el borde del " + nombres[e] + " se mueve " + Math.abs(bordeModelo - bordeExacto)
                            + " bloques (modelo=" + bordeModelo + " exacto=" + bordeExacto + ")");
        }
    }

    /**
     * LA PROPIEDAD VISUAL: una antorcha sola no se ve a 100 bloques y un pueblo si. En 8 bits.
     */
    @Test
    void unaAntorchaSolaNoSeVeALaLejaniaYUnPuebloSi() {
        float sola = unaAntorcha().irradiancia(100, 70, 0) * 255f;
        float muchos = pueblo().irradiancia(100, 70, 0) * 255f;
        System.out.println("[pase] a 100 bloques: antorcha=" + sola + "/255 pueblo=" + muchos + "/255");
        assertTrue(sola < 1f, "una antorcha sola a 100 bloques no aporta (da " + sola + ")");
        assertTrue(muchos >= 6f, "un pueblo de 40 si (da " + muchos + ")");
    }

    /**
     * EL COSTE: si el contrato solo se cumple a 10.000 visitas por punto, no se puede portar.
     *
     * <p>Se mide en una escena REALISTA (pueblo + lago + 300 fuentes sueltas repartidas), que es lo que
     * hace que un arbol se recorra de verdad. (o_-)</p>
     */
    @Test
    void elCostePorPuntoEsBajo() {
        PaseLuz p = new PaseLuz();
        for (int i = 0; i < 40; i++) {
            p.anadir((i % 8) - 4 + 300, 70, (i / 8) - 2, 14, 0xFFAA33);
        }
        for (int i = 0; i < 64; i++) {
            p.anadir((i % 8) - 4 - 200, 70, (i / 8) - 4, 15, 0xFF8020);
        }
        for (int i = 0; i < 300; i++) {
            p.anadir(((i * 71) % 1000) - 500, 70, ((i * 37) % 1000) - 500, 14, 0xFFFFFF);
        }
        p.reiniciarCoste();
        int puntos = 0;
        float suma = 0f;
        for (int x = -500; x <= 500; x += 10) {
            for (int z = -500; z <= 500; z += 10) {
                suma += p.irradiancia(x, 70, z);
                puntos++;
            }
        }
        float coste = p.visitas() / (float) puntos;
        System.out.println("[pase] coste con " + p.hojasConLuz() + " hojas con luz: "
                + String.format(java.util.Locale.ROOT, "%.1f", coste) + " visitas por punto"
                + " (luz media " + String.format(java.util.Locale.ROOT, "%.4f", suma / puntos) + ")");
        assertTrue(coste <= 64f, "el pase unico tiene que costar menos de 64 visitas por punto (da "
                + coste + "): por encima de eso no se porta a un kernel con 32.768 celdas");
    }

    /** La ley del nodo y la del emisor tienen que coincidir fuera del alcance de este. (o_-) */
    @Test
    void laLeyDelNodoEsLaDelEmisorSumada() {
        // Desde 8 (DIST_MIN): por debajo, la ley del nodo usa la distancia minima y no es comparable.
        for (int nivel = 8; nivel <= 15; nivel++) {
            for (int d = nivel; d <= 400; d++) {
                float emisor = PaseLuz.peso(nivel, d);
                float nodo = PaseLuz.irradianciaNodo(PaseLuz.intensidadDeNivel(nivel), d);
                assertEquals(emisor, nodo, Math.max(1e-6f, emisor * 1e-4f),
                        "nivel " + nivel + " a " + d + " bloques: el nodo tiene que dar lo mismo");
            }
        }
    }
}
