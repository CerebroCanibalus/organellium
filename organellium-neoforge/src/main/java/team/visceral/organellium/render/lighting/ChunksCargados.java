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

    private ChunksCargados() {
    }

    /**
     * El chunk de esa columna, o {@code null} si no esta cargado ahora mismo.
     *
     * @param level el nivel del que se lee (en el cliente, {@code ClientLevel}).
     * @param sx    columna de chunk en X.
     * @param sz    columna de chunk en Z.
     */
    public static LevelChunk de(LevelReader level, int sx, int sz) {
        pedidos++;
        if (!(level instanceof Level lvl)) {
            ausentes++;
            return null;
        }
        ChunkSource src = lvl.getChunkSource();
        if (!src.hasChunk(sx, sz)) {
            // [DELTA] LUMINA PERF: la respuesta barata. Un chunk que no esta NO se pide desde el
            // hilo de render: pedirlo es lo que mete la generacion del mundo dentro del frame. (x_x)
            ausentes++;
            return null;
        }
        ChunkAccess access = src.getChunk(sx, sz, ChunkStatus.FULL, false);
        if (access instanceof LevelChunk chunk) {
            return chunk;
        }
        ausentes++;
        return null;
    }

    /** Cuantas veces se pidio y cuantas no estaban. Sin esto, "no hay dato" es una hipotesis. (o_-) */
    public static String stats() {
        return "chunks: pedidos=" + pedidos + " ausentes=" + ausentes;
    }

    public static void reiniciarContadores() {
        pedidos = 0;
        ausentes = 0;
    }
}
