// [DELTA] LUMINA PERF (2026-12-03) - Module: neoforge
//
// EL CACHE DE LA REJILLA: LA REJILLA DE SOLIDEZ, EN DISCO, PARA NO REBARRERLA.
//
// POR QUE EXISTE. MEDIDO el 03-12 con `[tiron]`: de los frames donde LUMINA es el DUENO, la pieza que
// manda es `grilla` (12-34 ms por frame). El barrido de una seccion EN FRIO cuesta ~0,5 ms (4.096
// lecturas de paleta + la clasificacion de opacidad por estado) y el presupuesto de recuperacion
// barre 64 por frame => 32 ms por frame. El cache de TILES del disco ya evita el horneado, pero no el
// barrido: la clave del tile se calcula CON la rejilla, asi que sin rejilla no hay nada que preguntar.
// Guardar la rejilla rompe ese circulo.
//
// UN FICHERO POR COLUMNA, NO POR SECCION. Medido a la mala: un fichero por seccion (1 KB) cuesta
// ~156 us por lectura en Windows (abrir + leer + cerrar), asi que sembrar las 8.000 de golpe costo
// **1.250 ms en UN frame** (`rejilla[secciones=8000 pico=1250.51ms@8000]`). Por columna son 400
// lecturas de 24 KB (~6 us por seccion) y ademas la columna entera se queda en memoria.
//
// FORMATO (`<cx>.<cz>.bin`):
//   cabecera: magic "ORGg" (4) + version (4) + huella (4) + entradas (4)   = 16 B
//   entrada : secY (4) + 256 ints little-endian (1.024 B)                  = 1.028 B
//
// LA CONFIANZA, DICHA EN VOZ ALTA: un fichero de rejilla NO se puede validar sin releer el mundo.
// Por eso esto es una SEMILLA: la primera vuelta del barrido usa el disco y deja el slot marcado, y la
// SIGUIENTE vuelta relee el mundo y compara (si cambio, el camino normal marca sucio y rehornea).
// Riesgo declarado: una ventana de ~2 s con la rejilla de la sesion anterior en las secciones que
// hayan cambiado con el juego cerrado.
//
// LA HUELLA invalida todo de golpe si cambia la CLASIFICACION de opacidad (`codigoDe`) o el estado de
// las sombras de bloque: la rejilla es funcion de esos dos, no solo del mundo. Misma regla que ya se
// incumplio tres veces en el cache de tiles: "la version es la de la LEY, no la del mundo".
//
// ASCII puro. (^_^)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import net.vulkanmod.Initializer;

/**
 * [DELTA] LUMINA PERF (2026-12-03) La rejilla de solidez, en disco, por columna de chunk. (o_-)
 */
public final class GridCache {

    private static final int MAGIC = 0x4F524767;            // "ORGg"
    /** Sube cuando cambie la CLASIFICACION de opacidad (ver `VoxelOccupancy.codigoDe`). (x_x) */
    private static final int VERSION = 1;
    private static final int WORDS = VoxelOccupancy.WORDS32_PER_SECTION;
    private static final int BYTES_PALABRAS = WORDS * Integer.BYTES;
    private static final int CABECERA = 16;
    private static final int ENTRADA = 4 + BYTES_PALABRAS;

    /** Columnas que se quedan en memoria (cada una son 24 KB como mucho). 400 = la caja entera. (o_-) */
    private static final int COLUMNAS_EN_MEMORIA = 512;
    /** Ficheros que se reescriben por frame (24 KB cada uno como mucho). (o_-) */
    private static final int ESCRITURAS_POR_FRAME = 2;

    /** columnKey -> (secY -> palabras). */
    private static final Map<Long, Map<Integer, int[]>> MEMO = new HashMap<>();
    /** columnKey de las que hay que reescribir el fichero. */
    private static final java.util.LinkedHashSet<Long> SUCIAS = new java.util.LinkedHashSet<>();

    private static long servidas;
    private static long escritas;
    private static long rechazadas;
    private static long verificar;

    /**
     * [DELTA] LUMINA PERF (2026-12-03): EL INTERRUPTOR (`organellium.light.gridcache`, ahora OFF por
     * defecto).
     *
     * <p>MEDIDO en la partida del General (03-12): con el cache ON, `sembradas=39.211`,
     * `guardadas=66.193` y `grillaBuilds=19.504` en 7 min: la semilla y su verificacion duplicaban el
     * trabajo (sembrar + releer) y las escrituras se repitian cada vez que la caja se movia. Con el
     * atajo de las secciones uniformes (`VoxelOccupancy.build`) leer el mundo ya es barato, asi que
     * el cache no compensa. Se deja la pieza para el dia que haya un mundo con el disco caliente y se
     * pueda medir; hoy el default es OFF y `organellium.light.gridcache=true` lo enciende. (o_-)</p>
     */
    private static final boolean ON =
            team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(
                    "organellium.light.gridcache", false);

    private GridCache() {
    }

    private static Path dir() {
        Path base = OrganelliumFieldCache.dir();
        if (base == null) {
            return null;
        }
        Path d = base.resolve("grid");
        try {
            Files.createDirectories(d);
        } catch (Throwable t) {
            return null;
        }
        return d;
    }

    /** Lo que invalida TODOS los ficheros si cambia (version de la clasificacion + sombras). (o_-) */
    static int huella() {
        int h = 0x9E3779B9 ^ VERSION;
        h = h * 31 + (team.visceral.organellium.glue.config.LuminaConfig.blockShadowsEnabled() ? 1 : 0);
        return h;
    }

    private static Path fichero(Path dir, int cx, int cz) {
        return dir.resolve(cx + "." + cz + ".bin");
    }

    /** El indice vertical de la columna: la seccion de mundo `sy`. (o_-) */
    private static long claveColumna(int sx, int sz) {
        return ((long) sx << 32) ^ (sz & 0xFFFFFFFFL);
    }

    /**
     * La rejilla guardada de esa seccion, o null si no hay (o es de otra version).
     *
     * <p>La columna se lee UNA vez y se queda en memoria: sembrar 24 secciones de la misma columna
     * cuesta una lectura, no 24.</p>
     */
    public static int[] cargar(int sx, int sy, int sz) {
        if (!ON) {
            return null;
        }
        long col = claveColumna(sx, sz);
        Map<Integer, int[]> entradas = MEMO.get(col);
        if (entradas == null) {
            entradas = leerColumna(sx, sz);
            if (entradas == null) {
                return null;
            }
            if (MEMO.size() >= COLUMNAS_EN_MEMORIA) {
                MEMO.clear();                  // barato: se rellenara con las columnas que se usen
            }
            MEMO.put(col, entradas);
        }
        int[] words = entradas.get(sy);
        if (words == null) {
            return null;
        }
        servidas++;
        return words;
    }

    private static Map<Integer, int[]> leerColumna(int sx, int sz) {
        Path d = dir();
        if (d == null) {
            return null;
        }
        Path f = fichero(d, sx, sz);
        if (!Files.isRegularFile(f)) {
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(f);
            if (bytes.length < CABECERA
                    || ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(8) != huella()) {
                rechazadas++;
                return null;
            }
            Map<Integer, int[]> out = desempacar(bytes);
            if (out == null) {
                rechazadas++;
            }
            return out;
        } catch (Throwable t) {
            rechazadas++;
            return null;
        }
    }

    /** Encola el guardado de una seccion: se escribe su COLUMNA en el frame, con tope. (o_-) */
    public static void guardar(int sx, int sy, int sz, int[] words) {
        if (!ON || words == null || words.length != WORDS) {
            return;
        }
        long col = claveColumna(sx, sz);
        Map<Integer, int[]> entradas = MEMO.get(col);
        if (entradas == null) {
            entradas = leerColumna(sx, sz);
            if (entradas == null) {
                entradas = new HashMap<>();
            }
            if (MEMO.size() >= COLUMNAS_EN_MEMORIA) {
                MEMO.clear();
            }
            MEMO.put(col, entradas);
        }
        int[] copia = new int[WORDS];
        System.arraycopy(words, 0, copia, 0, WORDS);
        entradas.put(sy, copia);
        SUCIAS.add(col);
    }

    /** Reescribe hasta {@link #ESCRITURAS_POR_FRAME} columnas sucias. (o_-) */
    public static void flush() {
        if (!ON || SUCIAS.isEmpty()) {
            return;
        }
        Path d = dir();
        if (d == null) {
            return;
        }
        for (int i = 0; i < ESCRITURAS_POR_FRAME && !SUCIAS.isEmpty(); i++) {
            long col = SUCIAS.iterator().next();
            SUCIAS.remove(col);
            Map<Integer, int[]> entradas = MEMO.get(col);
            if (entradas == null) {
                continue;
            }
            int cx = (int) (col >> 32);
            int cz = (int) (col & 0xFFFFFFFFL);
            escribir(d, cx, cz, entradas);
        }
    }

    private static void escribir(Path d, int cx, int cz, Map<Integer, int[]> entradas) {
        Path f = fichero(d, cx, cz);
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try {
            byte[] bytes = empacar(entradas, huella());
            Files.write(tmp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            try {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable sinAtomico) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
            escritas++;
        } catch (Throwable t) {
            if (escritas == 0) {
                Initializer.LOGGER.warn("[GridCache] no pude escribir {}: {}", f.getFileName(),
                        t.toString());
            }
        }
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-03): la columna como bytes (funcion PURA: la puerta la fija).
     *
     * <p>Cabecera con magic, version, huella y numero de entradas. Los cuatro se comprueban al leer:
     * un fichero de otra version o de otra clasificacion de opacidad se rechaza ENTERO.</p>
     */
    static byte[] empacar(Map<Integer, int[]> entradas, int huella) {
        int n = entradas.size();
        byte[] bytes = new byte[CABECERA + n * ENTRADA];
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, MAGIC);
        bb.putInt(4, VERSION);
        bb.putInt(8, huella);
        bb.putInt(12, n);
        int off = CABECERA;
        for (Map.Entry<Integer, int[]> e : entradas.entrySet()) {
            bb.putInt(off, e.getKey());
            int[] words = e.getValue();
            for (int i = 0; i < WORDS; i++) {
                bb.putInt(off + 4 + i * Integer.BYTES, words[i]);
            }
            off += ENTRADA;
        }
        return bytes;
    }

    /** El inverso de {@link #empacar}; null si la cabecera, el tamano o una entrada no cuadran. (o_-) */
    static Map<Integer, int[]> desempacar(byte[] bytes) {
        if (bytes == null || bytes.length < CABECERA) {
            return null;
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getInt(0) != MAGIC || bb.getInt(4) != VERSION) {
            return null;
        }
        int n = bb.getInt(12);
        if (n < 0 || n > 64 || bytes.length != CABECERA + n * ENTRADA) {
            return null;
        }
        Map<Integer, int[]> out = new HashMap<>();
        int off = CABECERA;
        for (int k = 0; k < n; k++) {
            int sy = bb.getInt(off);
            int[] words = new int[WORDS];
            for (int i = 0; i < WORDS; i++) {
                words[i] = bb.getInt(off + 4 + i * Integer.BYTES);
            }
            out.put(sy, words);
            off += ENTRADA;
        }
        return out;
    }

    /** La huella que invalida todos los ficheros (para el test). (o_-) */
    static int huellaPublica() {
        return huella();
    }

    /** Se pidio verificar una semilla (contador de la telemetria). (o_-) */
    public static void pedirVerificacion() {
        verificar++;
    }

    public static String stats() {
        return "rejillaDisco: servidas=" + servidas + " escritas=" + escritas
                + " rechazadas=" + rechazadas + " verificar=" + verificar
                + " columnas=" + MEMO.size() + " sucias=" + SUCIAS.size();
    }

    /** Otro mundo: la memoria y las columnas sucias son de ESTE. (o_-) */
    public static void reiniciarMundo() {
        MEMO.clear();
        SUCIAS.clear();
    }
}
