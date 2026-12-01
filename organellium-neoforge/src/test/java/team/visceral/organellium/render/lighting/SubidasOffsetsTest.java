// [DELTA] LUMINA 2.0 (2026-11-19) - Module: neoforge
//
// LA PUERTA DE LAS SUBIDAS AL ATLAS: UN OFFSET POR SECCION Y UN SOLO `reset()` POR FRAME.
//
// POR QUE EXISTE (y por que es textual): el mismo defecto se ha pagado DOS veces en dos semanas.
// `recordCopyCmd` es APPEND y los computes se ejecutan al FINAL del command buffer, asi que N
// subidas al offset 0 seguidas de N dispatches hacen que TODOS lean la ULTIMA. Sintoma: tiles de
// 16x16 bloques con la luz de OTRA seccion, que cambian cada frame -"trozeado, cuadrado y
// parpadeante", el reporte del General del 19-11-.
//
//   1) `uploadAlbedo` (T3-v): 8 subidas al offset 0 => 7 de cada 8 tiles con el albedo de otra.
//      Medido: 3891/4096 muestras coincidian y las 205 que no eran las celdas de los `fill`.
//   2) `uploadCached`: N subidas al offset 0 => todas las secciones servidas del cache en un frame
//      recibian el tile de la ultima. Con el cache sirviendo ~1.200 secciones por sesion (P2b-3)
//      se ve el mundo entero a parches.
//
// No hay forma de gatear esto sin GPU (el defecto vive en el orden de un command buffer), asi que
// se fija el CONTRATO en el codigo: el `reset()` va ANTES del bucle (uno por frame) y cada copia
// pasa SU offset al binding. OJO: contar ocurrencias NO basta -el codigo roto tenia exactamente un
// `reset()`, solo que dentro del bucle-, asi que la puerta compara POSICIONES.
//
// ASCII puro. (x_x)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class SubidasOffsetsTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");

    /**
     * El fuente SIN los comentarios de linea.
     *
     * <p>Hace falta porque el javadoc de este mismo arreglo NOMBRA el defecto (un `reset()` del buffer
     * dentro del bucle) y contarlo como codigo haria que la puerta fallara por documentarse. (o_-)</p>
     */
    private static String sinComentarios(String texto) {
        StringBuilder sb = new StringBuilder(texto.length());
        for (String linea : texto.split("\n", -1)) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        return sb.toString();
    }

    private static int cuenta(String texto, String aguja) {
        int n = 0;
        int i = 0;
        while ((i = texto.indexOf(aguja, i)) >= 0) {
            n++;
            i += aguja.length();
        }
        return n;
    }

    private static void unResetAntesDelBucle(String src, String buffer, String bucle) {
        int iReset = src.indexOf(buffer + ".reset()");
        int iBucle = src.indexOf(bucle);
        assertTrue(iReset >= 0, "no encuentro el reset de " + buffer + ": el contrato cambio");
        assertTrue(iBucle >= 0, "no encuentro el bucle de " + buffer + ": el contrato cambio");
        assertTrue(iReset < iBucle,
                "el reset de " + buffer + " tiene que estar ANTES del bucle (uno por FRAME). Dentro del "
                        + "bucle todas las copias caen en el offset 0 y todos los dispatches leen la "
                        + "ultima: tiles de 16x16 con la luz de OTRA seccion (landmine 164b)");
        assertTrue(cuenta(src, buffer + ".reset()") == 1,
                "un solo reset de " + buffer + " en todo el metodo: dos es el defecto otra vez");
    }

    @Test
    void laSubidaDelCacheUsaUnTrozoPorSeccionYUnResetPorFrame() throws Exception {
        String src = sinComentarios(Files.readString(CAMPO));
        unResetAntesDelBucle(src, "uploadBuffer", "for (int i = 0; i < cachedCount; i++)");
        assertTrue(src.contains("long offsetCopia = uploadBuffer.getUsedBytes()"),
                "cada subida tiene que llevar SU offset (getUsedBytes DESPUES del de la anterior)");
        assertTrue(src.contains("new ComputePipeline.BufferResource(uploadBuffer.getId(), offsetCopia"),
                "y el binding tiene que usar ese offset, no 0");
    }

    @Test
    void laSubidaDelAlbedoConservaSuContrato() throws Exception {
        String src = sinComentarios(Files.readString(CAMPO));
        unResetAntesDelBucle(src, "uploadBufferAlbedo",
                "for (int i = 0; i < ALBEDO_UPLOADS_PER_FRAME; i++)");
        assertTrue(src.contains("long offsetCopia = uploadBufferAlbedo.getUsedBytes()"),
                "el albedo ya lo hacia bien: la puerta lo protege de una regresion");
        // [DELTA] S5-V6 (2026-11-23): EL SLOT SE TOMA DENTRO DEL BUCLE, DESPUES DEL PRESUPUESTO.
        // Tomarlo fuera (`int slot = tomarSucia(); while (slot >= 0 && ...)`) DESCARTA el que sobra:
        // `tomarSucia` ya lo marca limpio y esa seccion no se sube NUNCA. MEDIDO en la partida del
        // General: `albedo[sucias=6896]` de 8000, con la cola creciendo y sin censo. (x_x)
        int iFor = src.indexOf("for (int i = 0; i < ALBEDO_UPLOADS_PER_FRAME; i++)");
        int iToma = src.indexOf("int slot = SectionAlbedo.tomarSucia();");
        assertTrue(iFor >= 0, "no encuentro el bucle del albedo: el contrato cambio");
        assertTrue(iToma > iFor,
                "el slot tiene que tomarse DENTRO del bucle: fuera, el que sobra se descarta sin subir");
        assertTrue(src.contains("System.nanoTime() - t0Albedo > ALBEDO_NS"),
                "el presupuesto tiene que ser por RELOJ: un tope por frame son 144/s a 18 fps contra "
                        + "un productor de ~320/s (la cola crece hasta el tope del anillo)");
    }
}
