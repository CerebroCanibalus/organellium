// [DELTA] TAMIZ T2 (2026-12-25) - Module: neoforge
package team.visceral.organellium.render.tamiz;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeshShaderGateTest {

    @ParameterizedTest(name = "flag={0} ext={1} task={2} mesh={3} maxV={4} maxP={5} -> {6}")
    @CsvSource({
            "false, true,  true,  true,  128, 256, flag_off",
            "true,  false, true,  true,  128, 256, sin_extension",
            "true,  true,  false, true,  128, 256, sin_task_shader",
            "true,  true,  true,  false, 128, 256, sin_mesh_shader",
            "true,  true,  true,  true,  63,  256, max_output_vertices",
            "true,  true,  true,  true,  128, 127, max_output_primitives",
            "true,  true,  true,  true,  64,  128, OK",
            "true,  true,  true,  true,  256, 256, OK"
    })
    void decideConMotivo(boolean flag, boolean ext, boolean task, boolean mesh, int maxV, int maxP,
                         String esperado) {
        String motivo = MeshShaderGate.motivoRechazo(flag, ext, task, mesh, maxV, maxP);
        if ("OK".equals(esperado)) {
            assertNull(motivo, "deberia habilitar");
            assertTrue(MeshShaderGate.habilitar(flag, ext, task, mesh, maxV, maxP));
        } else {
            assertEquals(esperado, motivo);
            assertFalse(MeshShaderGate.habilitar(flag, ext, task, mesh, maxV, maxP));
        }
    }

    @Test
    void losMinimosSonLosDeLaSpec() {
        assertEquals(64, MeshShaderGate.MIN_OUTPUT_VERTICES);
        assertEquals(128, MeshShaderGate.MIN_OUTPUT_PRIMITIVES);
    }
}
