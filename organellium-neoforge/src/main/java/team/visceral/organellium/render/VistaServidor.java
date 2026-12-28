// [DELTA] LUMINA PERF (2026-12-21): RADIO DE VISTA DEL SERVIDOR INTEGRADO MAS ALLA DE 32.
//
// POR QUE EXISTE: el cliente puede pedir 48/64 (ver DistanciaVista + AT de OptionInstance), pero
// vanilla topa el LADO SERVIDOR en dos sitios, y sin tocarlos el cliente pide 48 y el servidor
// manda 32:
//   - ChunkMap.setServerViewDistance hace Mth.clamp(p, 2, 32)  => serverViewDistance = 32;
//   - DistanceManager crea `new PlayerTicketTracker(32)`: su mapa de distancias BFS
//     (FixedPlayerDistanceChunkTracker) no guarda chunks a mas de 32 de un jugador, asi que los
//     chunks 33..48 nunca reciben ticket PLAYER y no se cargan.
//   (IntegratedServer escribe view = max(2, options.renderDistance) cada tick, que con nuestro
//    DistanciaVista vale 48; el unico muro es el clamp de arriba.)
//
// TOPE = 125, NO 127/128 (medido en el codigo de vanilla, no supuesto):
//   - `ClientInformation.viewDistance` viaja en un BYTE con signo: 127 es el maximo de la red
//     (128 llegaria como -128; DistanciaVista.MAX ya es 127/125);
//   - `FixedPlayerDistanceChunkTracker` guarda las distancias en Long2ByteMap y el centinela es
//     `(byte)(maxDistance + 2)`: con maxDistance = 126 el centinela es 128 -> -128 (negativo =>
//     `haveTicketFor` dice true para TODO el mundo). Con 125 el centinela es 127 y cabe.
//
// CON EL FLAG A 0 (default) DEVUELVE 32: los dos mixins reciben exactamente el valor de vanilla,
// bit a bit. Se lee al cargar la clase (una vez, al construir el servidor): el jugador escribe
// `organellium.render.distancia=48` en config/organellium-engine.properties y reinicia. (o_-)
package team.visceral.organellium.render;

import team.visceral.organellium.glue.config.OrganelliumFlags;
import team.visceral.organellium.render.merma.Merma;

public final class VistaServidor {

    /** Tope de vanilla en ChunkMap/DistanceManager. (o_-) */
    public static final int VANILLA = 32;
    /** Tope propio: centinela `(byte)(max + 2)` de FixedPlayerDistanceChunkTracker <= 127. (x_x) */
    public static final int MAX = 125;

    // [DELTA] MERMA (2026-12-23) HOTFIX: con MERMA (modo auto/on) el flag `render.distancia` es
    // la vista LEJANA del cliente, NO lo que el servidor debe cargar: el radio del servidor se
    // queda en 32 de vanilla. Antes salia 124 del flag y `ChunkMap.setServerViewDistance` dejaba
    // pasar un 124 al sistema de chunks (Index 55/56 fuera de 46 en ChunkTaskPriorityQueue).
    // Con MERMA apagado (`organellium.merma=false`) se conserva el camino viejo hasta MAX. (o_-)
    private static final int RADIO = Merma.lejos(VANILLA + 1) ? VANILLA
            : Math.max(VANILLA, Math.min(MAX,
                    OrganelliumFlags.getInt("organellium.render.distancia", 0)));

    private VistaServidor() {
    }

    /** Radio de BFS de PlayerTicketTracker y tope de ChunkMap.setServerViewDistance. (o_-) */
    public static int radio() {
        return RADIO;
    }

    /** Tope que sustituye al 32 de `Mth.clamp(p, 2, 32)` en ChunkMap.setServerViewDistance. (o_-) */
    public static int topeChunkMap() {
        return RADIO;
    }
}
