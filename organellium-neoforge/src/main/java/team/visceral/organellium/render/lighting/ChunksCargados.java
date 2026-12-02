// [DELTA] LUMINA PERF (2026-12-01): EL CHUNK, SIN ESPERAR.
//
// QUE HACE: devuelve el chunk de una seccion SI YA ESTA CARGADO, y null si no. Nunca espera.
//
// POR QUE EXISTE (medido 01-12, A/B corto): el frame mas caro de la sesion tenia `grilla=40,32 ms`
// y caia en la MISMA ventana en la que el mundo estaba generando chunks (`[W-GPU coral] tablero:
// 1089 columnas`). Los tres barridos pedian el chunk con
// `level.getChunk(sx, sz, ChunkStatus.FULL, false)`: el `false` significa "no lo PIDAS", pero no
// significa "no esperes" -- si el chunk esta en generacion, la llamada se queda ahí, EN EL HILO DE
// RENDER, y el frame entero paga la espera.
//
// LA FORMA SIN ESPERA: preguntar primero (`hasChunk`), y solo leer si la respuesta es si. Si no
// esta, el que llama decide: los barridos dejan el slot con `SELLO_INVALIDO` (que ya se reintenta,
// `reintentosGrilla`), y el horneado lo trata como "no lo se" (que ya no deja pasar luz).
//
// OJO: esto NO arregla por si solo el pico de 40 ms. El pico puede ser VOLUMEN (64 secciones de
// golpe, o las 8.000 del rebuild completo) y no espera. Para eso estan los contadores de abajo, que
// separan "cuantas secciones" de "cuanto tardo". Sin numero, no se toca nada mas. (x_x)
//
// ASCII puro.
package team.visceral.organellium.render.lighting;

import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;

/** El chunk de una seccion, solo si ya esta cargado. Nunca bloquea el hilo que llama. (o_-) */
public final class ChunksCargados {

    private static long pedidos;
    private static long ausentes;

    // [DELTA] LUMINA PERF (2026-12-01) **QUIEN PIDE, POR SEPARADO.**
    //
    // MEDIDO en el banco: `ausentes` es el 64-83 % de los pedidos y NO baja con el tiempo (por ventana:
    // 100|43|63|73|86|86|87|84|83|83|82 %). O sea que la caja pasa la vida pidiendo secciones cuyo
    // chunk no esta. Un total no dice QUE pieza hace esas peticiones ni donde esta el arreglo: los tres
    // consumidores son el barrido de la rejilla, el barrido de emisores y el reintento de secciones.
    // Contar por consumidor ANTES de tocar nada es el metodo que ya funciono con `EstadoSeccion`. (x_x)
    private static final String[] ORIGEN = {"grilla", "emisores", "reintento"};
    private static final long[] PEDIDOS = new long[3];
    private static final long[] AUSENTES = new long[3];

    private ChunksCargados() {
    }

    /** Atajo del barrido de la rejilla (origen 0). (o_-) */
    public static LevelChunk de(LevelReader level, int sx, int sz) {
        return de(level, sx, sz, 0);
    }

    /**
     * El chunk de esa columna, o {@code null} si no esta cargado ahora mismo.
     *
     * @param origen 0 = barrido de la rejilla, 1 = barrido de emisores, 2 = reintento de secciones.
     */
    public static LevelChunk de(LevelReader level, int sx, int sz, int origen) {
        int o = (origen >= 0 && origen < ORIGEN.length) ? origen : 0;
        pedidos++;
        PEDIDOS[o]++;
        if (!(level instanceof Level lvl)) {
            ausentes++;
            AUSENTES[o]++;
            return null;
        }
        ChunkSource src = lvl.getChunkSource();
        if (!src.hasChunk(sx, sz)) {
            // [DELTA] LUMINA PERF: la respuesta barata. Un chunk que no esta NO se pide desde el
            // hilo de render: pedirlo es lo que mete la generacion del mundo dentro del frame. (x_x)
            ausentes++;
            AUSENTES[o]++;
            return null;
        }
        ChunkAccess access = src.getChunk(sx, sz, ChunkStatus.FULL, false);
        if (access instanceof LevelChunk chunk) {
            return chunk;
        }
        ausentes++;
        AUSENTES[o]++;
        return null;
    }

    /** Cuantas veces se pidio y cuantas no estaban, POR CONSUMIDOR. (o_-) */
    public static String stats() {
        StringBuilder sb = new StringBuilder("chunks: pedidos=").append(pedidos)
                .append(" ausentes=").append(ausentes).append(" |");
        for (int i = 0; i < ORIGEN.length; i++) {
            long p = PEDIDOS[i];
            sb.append(' ').append(ORIGEN[i]).append('=').append(AUSENTES[i]).append('/').append(p);
            if (p > 0) {
                sb.append('(').append(Math.round(100.0 * AUSENTES[i] / p)).append("%)");
            }
        }
        return sb.toString();
    }

    public static void reiniciarContadores() {
        pedidos = 0;
        ausentes = 0;
        java.util.Arrays.fill(PEDIDOS, 0L);
        java.util.Arrays.fill(AUSENTES, 0L);
    }
}
