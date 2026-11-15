// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PERSISTENCIA DE LA LUZ LEJANA: los emisores descubiertos y el mapa de alturas, a disco.
//
// EL PROBLEMA QUE ARREGLA (item 2 de la lista del General): el barrido descubre los emisores de
// +-512 bloques a 4 chunks/frame => la primera vuelta tarda ~17 s. Hasta que termina, la escalera
// esta VACIA y el horizonte sale sin luz propia. Y como el barrido vive en RAM, CADA SESION empieza
// de cero: entras al mundo y durante 17 segundos el sol es lo unico que ilumina a lo lejos.
//
// LA FORMA: un fichero por mundo y dimension, en la MISMA carpeta que el cache de tiles
// (`organellium-lightcache/<dim>/`), con cabecera magica y VERSION. La version se sube cuando cambia
// el SIGNIFICADO de los datos (no cuando cambia el codigo): un fichero de otra version se DESCARTA
// sin drama, porque el barrido lo reconstruye.
//
// LO QUE ESTE FICHERO NO GARANTIZA (declarado): los datos del disco son de la ultima sesion. Si el
// jugador puso o quito luces mientras el juego estaba cerrado (otra instancia, un editor de mundo),
// la lista esta un poco vieja hasta que el barrido vuelve a pasar por esa zona (~17 s). Peor seria no
// tener nada: hoy no se ve NADA en ese tiempo. Y si el mundo es de otro, no hay riesgo: el fichero
// vive dentro de la carpeta del mundo.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * [DELTA] (2026-11-15) Formato del fichero de la luz lejana. <b>Sin dependencias de Minecraft</b> a
 * proposito: asi la puerta lo prueba con un directorio temporal y no hace falta un mundo.
 */
public final class LadderCache {

    /** "ORGL" en little-endian, el mismo magic que el cache de tiles. */
    private static final int MAGIC = 0x4C47424F;

    /**
     * [DELTA] (2026-11-15) LA VERSION ES LA DE LA LEY, NO LA DEL CODIGO.
     *
     * <p>Sube cuando cambia el SIGNIFICADO de lo que se guarda: el radio del barrido (que cambia el
     * numero de texeles del mapa de alturas), el tope de la lista, o el numero de enteros por emisor.
     * Un fichero de otra version se descarta y el barrido lo rehace: nunca se lee con otro layout.</p>
     */
    // [DELTA] (2026-11-15) SUBE A 2: el volcado ahora lleva tambien la REJILLA DE SECCIONES (el dato
    // de las cuevas) detras de las alturas, asi que un fichero de la version 1 tiene otro tamano y
    // otro layout. Se descarta solo (el checksum de tamano y esta version lo rechazan).
    public static final int VERSION = 2;

    /** El nombre del fichero dentro de la carpeta del cache. */
    public static final String FICHERO = "ladder.bin";

    private LadderCache() {
    }

    /**
     * Escribe emisores + alturas. Devuelve false si no se pudo (y NO es un error del juego: el
     * barrido sigue en RAM y se reintenta en la vuelta siguiente).
     *
     * <p>Se escribe a un TEMPORAL y se mueve al final: el cliente del banco termina con
     * {@code Runtime.halt} y una escritura a medias dejaria un fichero corrupto que la proxima sesion
     * leeria como valido. (o_-)</p>
     */
    public static boolean guardar(Path dir, int count, IntBuffer emisores, int[] alturas) {
        if (dir == null || emisores == null || alturas == null) {
            return false;
        }
        int n = Math.max(0, Math.min(count, LadderEmitters.MAX));
        try {
            Files.createDirectories(dir);
            Path destino = dir.resolve(FICHERO);
            Path temporal = dir.resolve(FICHERO + ".tmp");
            ByteBuffer buf = ByteBuffer.allocate(cabecera() + alturas.length * Integer.BYTES
                    + n * LadderEmitters.INTS * Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            buf.putInt(MAGIC);
            buf.putInt(VERSION);
            buf.putInt(LadderHeights.LADO);
            buf.putInt(LadderEmitters.MAX);
            buf.putInt(LadderEmitters.INTS);
            buf.putInt(n);
            for (int a : alturas) {
                buf.putInt(a);
            }
            for (int i = 0; i < n * LadderEmitters.INTS; i++) {
                buf.putInt(emisores.get(i));
            }
            buf.flip();
            Files.write(temporal, buf.array(), StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            Files.move(temporal, destino, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Lee el fichero. Devuelve el numero de emisores (0 = fichero valido pero vacio) o <b>-1</b> si no
     * hay fichero o no sirve (magic/version/layout distintos): en ese caso no toca nada de lo que le
     * pasan.
     */
    public static int cargar(Path dir, int[] emisores, int[] alturas) {
        if (dir == null || emisores == null || alturas == null) {
            return -1;
        }
        try {
            Path f = dir.resolve(FICHERO);
            if (!Files.isRegularFile(f)) {
                return -1;
            }
            byte[] crudo = Files.readAllBytes(f);
            if (crudo.length < cabecera() + alturas.length * Integer.BYTES) {
                return -1;
            }
            IntBuffer buf = ByteBuffer.wrap(crudo).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            if (buf.get(0) != MAGIC || buf.get(1) != VERSION
                    || buf.get(2) != LadderHeights.LADO
                    || buf.get(3) != LadderEmitters.MAX
                    || buf.get(4) != LadderEmitters.INTS) {
                return -1;
            }
            int n = Math.max(0, Math.min(buf.get(5), LadderEmitters.MAX));
            if (crudo.length < cabecera() + alturas.length * Integer.BYTES
                    + n * LadderEmitters.INTS * Integer.BYTES) {
                return -1;
            }
            int base = cabecera() / Integer.BYTES;
            for (int i = 0; i < alturas.length; i++) {
                alturas[i] = buf.get(base + i);
            }
            int off = base + alturas.length;
            for (int i = 0; i < emisores.length; i++) {
                emisores[i] = (i < n * LadderEmitters.INTS) ? buf.get(off + i) : 0;
            }
            return n;
        } catch (Exception e) {
            return -1;
        }
    }

    /** Los 6 enteros de cabecera, en bytes. */
    private static int cabecera() {
        return 6 * Integer.BYTES;
    }
}
