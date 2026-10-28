// [DELTA] (2026-10-28) OLEADA: puerta del motor de capas (barrera global).
package team.visceral.organellium.worldgen.pastor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.pastor.fake.CmFalso;

class OleadaTest {

    private static ChunkStatus SS;

    @BeforeAll
    static void arranqueVanilla() {
        TestBootstrap.vanilla();
        SS = ChunkStatus.STRUCTURE_STARTS;
    }

    @Test
    void laOleadaLlevaTodoElAreaAPorLaMismaCapa() {
        CmFalso cm = new CmFalso();
        PastorEstado estado = new PastorEstado(4096);
        int n = 4;
        List<Long> claves = new ArrayList<>();
        for (int x = 0; x < n; x++) {
            for (int z = 0; z < n; z++) {
                cm.crear(x, z);
                long k = ChunkPos.asLong(x, z);
                estado.registrar(k, -1); // nadie ha hecho ni EMPTY: la oleada empieza en la capa 0
                claves.add(k);
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            PastorOleada oleada = new PastorOleada(cm, cm::buscar, estado, pool, 16);
            oleada.correr(claves.stream().mapToLong(Long::longValue).toArray(), SS.getIndex());

            for (long k : claves) {
                assertEquals(SS.getIndex(), estado.status(k),
                        "toda el area tiene que llegar a la capa pedida");
            }
            assertEquals(1, cm.maxEjecucionesMismoPar(),
                    "dos hilos jamas aplican el mismo (chunk,status): el claim es la exclusion");
            assertEquals(0, cm.refsVivos(), "refcounts de cache parejos");
            assertEquals(0, cm.desequilibrios(), "releases sin descuadre");
            assertTrue(PastorOleada.CAPAS.get() >= SS.getIndex() + 1, "se corrieron las capas 0..objetivo");
        } finally {
            pool.shutdownNow();
        }
    }
}