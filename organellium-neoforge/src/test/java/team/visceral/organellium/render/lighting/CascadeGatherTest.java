// [DELTA] (2026-11-16) - Module: neoforge
//
// LA PUERTA DE LA AGREGACION LOCAL (Fase 2-3 de luz-cascadas): fija con numeros los SINTOMAS del
// General, para que el port a GPU no repita el velo / el apagado / la irregularidad.
//
// Los cuatro sintomas, como aserciones:
//   1. lago lejano ILUMINADO (no se apaga),
//   2. vacio lejano OSCURO (no hay velo),
//   3. sin saturacion (emisores lejanos no evictan los locales),
//   4. determinista.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class CascadeGatherTest {

    private static void lago(CascadeGather g, int cx, int cz, int y) {
        for (int x = cx - 8; x <= cx + 8; x += 4) {
            for (int z = cz - 8; z <= cz + 8; z += 4) {
                g.anadir(x, y, z, 15, 0xFF8020);       // lava
            }
        }
    }

    @Test
    void elLagoLejanoSeVeIluminado() {
        CascadeGather g = new CascadeGather();
        lago(g, 304, 4, 64);
        int[] rgb = new int[1];
        float i = g.celda(304, 64, 4, 16, 48, rgb);
        assertTrue(i > 0.5f, "el lago a 300 bloques tiene que salir ENCENDIDO (era el sintoma): " + i);
        assertEquals(0xFF8020, rgb[0], "y con su color");
    }

    @Test
    void elVacioLejanoSigueOscuro() {
        CascadeGather g = new CascadeGather();
        lago(g, 304, 4, 64);
        int[] rgb = new int[1];
        float i = g.celda(500, 64, 0, 16, 48, rgb);
        assertEquals(0f, i, "una zona vacia lejos NO puede iluminarse (no hay velo)");
    }

    @Test
    void noHayVeloDeUnaFuenteLejana() {
        // Un lago BRILLANTE en el origen no puede encender un punto a 400 bloques (eso seria el velo).
        CascadeGather g = new CascadeGather();
        lago(g, 0, 0, 64);
        int[] rgb = new int[1];
        float cerca = g.celda(0, 64, 0, 16, 48, rgb);
        float lejos = g.celda(400, 64, 0, 16, 48, rgb);
        assertTrue(cerca > 0.5f, "el lago local esta encendido");
        assertEquals(0f, lejos, "a 400 bloques, sin fuentes cerca, tiene que estar OSCURO (sin velo)");
    }

    @Test
    void noHaySaturacionPorEmisoresLejanos() {
        // El bug de la escalera: miles de emisores lejos EVICTABAN el lago local (lista global). Aqui no.
        CascadeGather a = new CascadeGather();
        lago(a, 300, 0, 64);
        int[] rgb = new int[1];
        float solo = a.celda(300, 64, 0, 16, 48, rgb);

        CascadeGather b = new CascadeGather();
        lago(b, 300, 0, 64);
        for (int x = -500; x <= -200; x += 2) {         // 15.000+ emisores MUY lejos
            for (int z = -150; z <= 150; z += 3) {
                b.anadir(x, 64, z, 15, 0xFFFFFF);
            }
        }
        float conRuido = b.celda(300, 64, 0, 16, 48, rgb);
        assertEquals(solo, conRuido,
                "anadir miles de emisores LEJOS no puede cambiar lo LOCAL (era la saturacion): "
                        + solo + " vs " + conRuido);
        assertEquals(0f, b.celda(100, 64, 0, 16, 48, rgb),
                "y una zona vacia ENTRE los dos no se enciende");
    }

    @Test
    void esDeterminista() {
        CascadeGather a = new CascadeGather();
        CascadeGather b = new CascadeGather();
        for (int k = 0; k < 50; k++) {
            int x = (k * 37) % 400 - 200;
            int z = (k * 53) % 400 - 200;
            a.anadir(x, 70, z, 14, 0x102030);
            b.anadir(x, 70, z, 14, 0x102030);
        }
        int[] ra = new int[1];
        int[] rb = new int[1];
        for (int px = -220; px <= 220; px += 37) {
            float ia = a.celda(px, 70, px / 2, 16, 48, ra);
            float ib = b.celda(px, 70, px / 2, 16, 48, rb);
            assertEquals(ia, ib, "misma entrada => misma salida (px=" + px + ")");
        }
    }
}
