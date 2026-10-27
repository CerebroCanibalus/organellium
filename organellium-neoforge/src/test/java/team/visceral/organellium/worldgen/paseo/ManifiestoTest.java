// [DELTA] (2026-10-27) ADR-0019 W1: gate de logica del MANIFIESTO (dedupe, tope, rotacion).
// Puro: sin GPU, sin ChunkMap - el Paseador se valida en su primer encendido (smoke), que es
// la ley de los gates ("un mixin/hilo gateado se prueba cuando se enciende"). (μ_μ)
package team.visceral.organellium.worldgen.paseo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

class ManifiestoTest {

    private static long clave(int x, int z) {
        return ChunkPos.asLong(x, z);
    }

    @Test
    void dedupeUnaEntradaPorChunk() {
        OrganelliumManifiesto m = new OrganelliumManifiesto();
        m.ofrecer(clave(3, 4), 5);
        m.ofrecer(clave(3, 4), 5);
        m.ofrecer(clave(3, 5), 5);
        assertEquals(2, m.tamano());
    }

    @Test
    void tomarLiberaLaClaveParaReentrega() {
        OrganelliumManifiesto m = new OrganelliumManifiesto();
        m.ofrecer(clave(0, 0), 5);
        OrganelliumManifiesto.Entrada e = m.tomar();
        assertNotNull(e);
        assertNull(m.tomar());
        // tras tomar, ofrecer de nuevo SI entra (la rotacion del paseo depende de esto)
        m.ofrecer(clave(0, 0), 5);
        assertNotNull(m.tomar());
    }

    @Test
    void reofrecirVaAlFinalYLlegaTrasLosDemas() {
        OrganelliumManifiesto m = new OrganelliumManifiesto();
        m.ofrecer(clave(1, 0), 5);
        OrganelliumManifiesto.Entrada primera = m.tomar();
        m.ofrecer(clave(2, 0), 5);
        m.reofrecir(primera);
        OrganelliumManifiesto.Entrada segunda = m.tomar();
        assertEquals(clave(2, 0), segunda.clave, "el rotado no adelanta a los nuevos");
        OrganelliumManifiesto.Entrada tercera = m.tomar();
        assertSame(primera, tercera);
    }

    @Test
    void topeDuroDeCola() {
        OrganelliumManifiesto m = new OrganelliumManifiesto();
        for (int i = 0; i < 100_000; i++) {
            m.ofrecer(clave(i, 7), 5);
        }
        assertTrue(m.tamano() <= 8192, "el manifiesto se desborda: " + m.tamano());
    }

    @Test
    void reofrecirNoDuplicaSiSiguenViva() {
        OrganelliumManifiesto m = new OrganelliumManifiesto();
        m.ofrecer(clave(9, 9), 5);
        OrganelliumManifiesto.Entrada e = new OrganelliumManifiesto.Entrada(clave(9, 9), 5);
        // (la entrada ya esta en cola sin tomar: re-ofrecerla no debe duplicar)
        int antes = m.tamano();
        m.reofrecir(e);
        assertEquals(antes, m.tamano());
    }
}
