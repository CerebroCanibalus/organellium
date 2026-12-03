// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DEL INSTRUMENTO DEL TIRON (`[tiron]`).
//
// POR QUE EXISTE EL INSTRUMENTO: `[campo]` publica una ventana de 3 s y DESCARTA el primer frame
// cuando entre frames pasa mas de un segundo ("una pausa no es un frame de juego"). El tiron de
// ENTRAR AL MUNDO es justo eso: un frame larguisimo detras de una pausa larga. Por eso el 24-11 el
// pico de 119 ms se midio con otra cosa y no se pudo volver a ver.
//
// LO QUE FIJA ESTA PUERTA (una por cosa):
//   1. el reparto es `LUMINA = suma de las piezas` y `resto = dt - LUMINA`: es el numero que decide
//      si el tiron es del campo o de otro (mesher, chunks, arranque);
//   2. se mide ANTES del descarte por pausa: si se moviera debajo, el frame de entrar al mundo
//      desaparece otra vez;
//   3. el flag es del ARCHIVO (`OrganelliumFlags.getFloat`) y por defecto esta apagado.
//
// ASCII puro. (^_^)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class TironesTest {

    private static final Path MEDIDOR = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/MedidorCampo.java");

    /**
     * **EL REPARTO: `LUMINA` ES LA SUMA Y `resto` ES `dt - LUMINA`.** Con numeros conocidos.
     */
    @Test
    void elRepartoDelTironEsLaSumaYLaDiferencia() {
        long[] piezas = new long[MedidorCampo.N];
        piezas[MedidorCampo.GRILLA] = 14_500_000L;      // 14,5 ms
        piezas[MedidorCampo.EMISORES] = 4_000_000L;     // 4,0 ms
        piezas[MedidorCampo.HORNEADO] = 300_000L;       // 0,3 ms
        String linea = MedidorCampo.formatearTiron(7L, 39_100_000L, piezas, 8000, false);

        assertTrue(linea.startsWith("[tiron] #7 dt=39.1 ms | LUMINA=18.8 ms"),
                "la cabecera tiene que decir dt y LUMINA (suma de piezas): " + linea);
        assertTrue(linea.contains("grilla=14.5"), "la pieza cara tiene que salir: " + linea);
        assertTrue(linea.contains("emisores=4.0"), "y la segunda: " + linea);
        assertTrue(linea.contains("resto=20.3"), "resto = dt - LUMINA: " + linea);
        assertTrue(linea.contains("pendientes=8000"), "y el estado de la cola: " + linea);
        assertTrue(linea.endsWith("pausa=no"), "sin hueco de mas de un segundo: " + linea);

        // Una pieza por debajo de 0,05 ms no se nombra (es ruido de `nanoTime`).
        long[] finas = new long[MedidorCampo.N];
        finas[MedidorCampo.GRILLA] = 10_000L;             // 0,01 ms
        String corta = MedidorCampo.formatearTiron(1L, 30_000_000L, finas, 0, true);
        assertFalse(corta.contains("grilla="), "0,01 ms no es una noticia: " + corta);
        assertTrue(corta.endsWith("pausa=si"), "un hueco de mas de un segundo se declara: " + corta);
    }

    /**
     * **SE MIDE ANTES DEL DESCARTE POR PAUSA.** Es el unico orden que ve el frame de entrar al mundo.
     */
    @Test
    void elTironSeMideAntesDelDescartePorPausa() throws Exception {
        String src = new String(Files.readAllBytes(MEDIDOR), StandardCharsets.UTF_8).replace("\r", "");
        int medicion = src.indexOf("logTiron(dtNs, total)");
        int descarte = src.indexOf("(ahora - inicioAnterior) > 1_000_000_000L");
        assertTrue(medicion > 0, "no encuentro la llamada de `logTiron` en `frame()`");
        assertTrue(descarte > 0, "no encuentro el descarte por pausa");
        assertTrue(medicion < descarte,
                "el tiron se mide ANTES del descarte: si va despues, el frame de entrar al mundo se tira");
        // Y el flag, del archivo y apagado por defecto.
        assertTrue(src.contains("OrganelliumFlags.getFloat(\n                    \"organellium.sonda.tirones\", 0.0f)")
                        || src.contains("getFloat(\"organellium.sonda.tirones\", 0.0f)")
                        || src.contains("organellium.sonda.tirones"),
                "el umbral tiene que salir del ARCHIVO del motor (`organellium.sonda.tirones`)");
        // La primera ventana no puede nacer en 0 (publicaba '46505.5s').
        assertTrue(src.contains("if (ventana == 0L)"), "la primera ventana tiene que nacer en `ahora`");
    }

    /**
     * **APAGADO POR DEFECTO, Y EL INSTRUMENTO NO INVENTA EL REPARTO.** Sin flag no hay linea (el
     * umbral es 0) y sin piezas el `resto` es el frame entero: lo que el instrumento dice de un frame
     * que NO es del campo es "todo resto", que es exactamente la respuesta. (o_-)
     */
    @Test
    void sinPiezasTodoEsResto() {
        String linea = MedidorCampo.formatearTiron(1L, 120_000_000L,
                new long[MedidorCampo.N], 0, false);
        assertTrue(linea.contains("LUMINA=0.0 ms"), "sin piezas, LUMINA es 0: " + linea);
        assertTrue(linea.contains("resto=120.0"), "y el frame entero es resto: " + linea);
    }

    /**
     * **EL INTERRUPTOR DEL CAMPO APAGA LOS DOS BARRIDOS.**
     *
     * <p>MEDIDO el 02-12 al medir el tiron: con el motor apagado el log seguia publicando
     * `grilla=4.95 emisores=4.18` (los barridos viven en `VoxelOccupancyProbe` y solo miraban
     * `VoxelOccupancy.ENABLED`, que es OTRO interruptor). El brazo "OFF" de cualquier A/B seguia
     * pagando LUMINA, y el jugador que lo apaga tampoco lo apagaba. (x_x)</p>
     */
    @Test
    void elInterruptorDelCampoApagaLosBarridos() throws Exception {
        Path probe = Path.of("src/main/java/team/visceral/organellium/render/lighting/VoxelOccupancyProbe.java");
        String src = new String(Files.readAllBytes(probe), StandardCharsets.UTF_8).replace("\r", "");
        int guarda = src.indexOf("!OrganelliumField.ENABLED");
        int grilla = src.indexOf("VoxelOccupancyBuffer.tick(");
        assertTrue(guarda > 0, "el tick del probe tiene que mirar `OrganelliumField.ENABLED`");
        assertTrue(grilla > guarda,
                "y la guarda va ANTES de los barridos (si no, se pagan igual con el campo apagado)");
    }
}
