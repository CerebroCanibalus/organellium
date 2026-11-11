// [DELTA] (2026-10-31) - Module: neoforge
//
// A5: LOS ARBOLES COMO LISTA, ESCRITOS EN EL ALMACEN.
//
// QUE HACE: para cada celda que el kombinat acaba de producir, predice las posiciones donde vanilla
// intentaria un arbol (los 2x2 chunks de la celda), pide los bloques a la GPU
// (`ArbolesGpu.producirDirecto`, que devuelve una LISTA de bloques, sin chunk) y los escribe en el
// almacen. Asi el LOD tiene bosque donde no hay chunks.
//
// DONDE SE LLAMA: en el hilo escritor del `Deposito`, entre el volcado de la celda y la marca
// `listo()`. Ese sitio NO es casual: escribir despues reabriria la landmine 55 (el mip y el mesher
// leen una seccion ya publicada desde otro hilo). Escribir antes de `listo()` es escribir donde
// nadie mira todavia. (o_-)
//
// LAS CUATRO PIEZAS QUE SE JUNTAN (todas existian; lo que faltaba era el cable):
//  1. `ArbolesPredictor.predecirCelda`  -> posiciones de un chunk que NO existe (biomas del
//     `BiomeSource`, altura y bloque del almacen via `NivelSuelto`).
//  2. `ArbolesGpu.producirDirecto`      -> los bloques, en GPU (con el oraculo de CPU de respaldo).
//  3. `NivelSuelto`                     -> el `WorldGenLevel` que no existe.
//  4. este fichero                      -> el escritor y la sonda.
//
// LA LUZ DE ESTOS BLOQUES ES "A CIELO" (nibble alto a 15). La propagacion de verdad es A6; ponerlos
// oscuros haria que el bosque del LOD saliera negro, y ponerlos a cielo es lo que hace el
// voxelizador con lo que esta por encima de la superficie. Se declara aqui para que nadie lo
// confunda con una medida. (o_-)
//
// APAGADO POR DEFECTO (`-Dorganellium.arboles.almacen=true` lo enciende): es la pieza que cambia el
// CONTENIDO del almacen y todavia no ha pasado una captura. La puerta es el bosque sin frontera
// contra los chunks. (x_x)
package team.visceral.organellium.worldgen.features;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;

import net.neoforged.neoforge.server.ServerLifecycleHooks;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import team.visceral.organellium.glue.config.OrganelliumFlags;
import team.visceral.organellium.worldgen.almacen.Almacen;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.PaletaLod;
import team.visceral.organellium.worldgen.lod.Voxel;

/**
 * Escribe los arboles de una celda en el almacen. Ver la cabecera del fichero.
 */
public final class ArbolesAlmacen {

    /**
     * [DELTA] (2026-11-01) ENCENDIDO POR DEFECTO: A5 paso la puerta (banco, brazo ON vs OFF: el
     * bosque CONTINUA en el LOD con el flag y el terreno queda PELADO sin el). Se lee con el LECTOR
     * CANONICO (`OrganelliumFlags`), no con `!"false".equalsIgnoreCase`, que trata `"0"` como ON
     * (landmine 72) y ademas no mira el archivo del jugador. Apagarlo: `-D...=false` o `=0`. (o_-)
     */
    public static final boolean ON =
            OrganelliumFlags.getBoolean("organellium.arboles.almacen", true);

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/ArbolesAlmacen");

    /**
     * [DELTA] (2026-11-07) LA FORMA, EN EL LOG. Landmine 88: un flag que no deja una linea con su
     * valor no esta medido (y aqui el sintoma es VISUAL, asi que sin la linea no hay forma de saber
     * cual de las dos formas corrio). (x_x)
     */
    static {
        LOGGER.info("[arboles] forma={} (organellium.arboles.forma.loca={})",
                ArbolGenerador.FORMA_LOCA ? "LOCA (estirada)" : "PORT de vanilla (blob/spruce/pine)",
                ArbolGenerador.FORMA_LOCA);
    }

    /** [DELTA] (2026-10-31) Contadores de la sonda: lo que NO se cuenta no se puede diagnosticar. (o_-) */
    private static final AtomicLong CELDAS = new AtomicLong();
    private static final AtomicLong PREDICHAS = new AtomicLong();
    private static final AtomicLong ESCRITAS = new AtomicLong();
    private static final AtomicLong SIN_GPU = new AtomicLong();
    private static final AtomicLong FALLOS = new AtomicLong();
    private static final AtomicLong CHUNKS_PEDIDOS = new AtomicLong();

    private ArbolesAlmacen() {
    }

    /**
     * [DELTA] (2026-10-31) PLANTA LOS ARBOLES DE UNA CELDA RECIEN VOLCADA.
     *
     * <p>Se llama desde el hilo escritor del deposito, ANTES de marcar las secciones como listas.
     * Nunca lanza: si algo falla se cuenta y la celda queda como estaba (sin arboles, que es el
     * estado de antes de A5). (o_-)</p>
     *
     * @param almacen el almacen donde vive la celda
     * @param startX el bloque X donde empieza la celda (nivel 0: 32 bloques de lado)
     * @param startZ idem en Z
     */
    public static void plantarCelda(Almacen almacen, int startX, int startZ) {
        if (!ON || almacen == null) {
            return;
        }

        try {
            plantar0(almacen, startX, startZ);
        } catch (Throwable t) {
            long n = FALLOS.incrementAndGet();

            if (n <= 3) {
                LOGGER.warn("[arboles] no se pudieron plantar en ({},{}): {}", startX, startZ,
                        t.toString());
            }
        }
    }

    private static void plantar0(Almacen almacen, int startX, int startZ) {
        MinecraftServer servidor = ServerLifecycleHooks.getCurrentServer();

        if (servidor == null) {
            return;   // no hay servidor (un test, el menu): no hay a quien preguntar (o_-)
        }

        ServerLevel nivel = servidor.overworld();
        ChunkGenerator generador = nivel.getChunkSource().getGenerator();
        Climate.Sampler muestreo = nivel.getChunkSource().randomState().sampler();

        NivelSuelto inventado = new NivelSuelto(nivel, generador.getBiomeSource(), muestreo,
                sueloDe(almacen));

        // La celda de nivel 0 son 32 bloques = 2x2 chunks. (o_-)
        int cx0 = startX >> 4;
        int cz0 = startZ >> 4;
        List<ArbolesConector.Decision> decisiones = new ArrayList<>();

        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                List<ArbolesConector.Decision> lote =
                        ArbolesPredictor.predecirCelda(inventado, generador,
                                new ChunkPos(cx0 + dx, cz0 + dz));

                if (lote == null) {
                    continue;   // la prediccion no esta disponible: esta celda se queda sin arboles (o_-)
                }

                decisiones.addAll(lote);
            }
        }

        CELDAS.incrementAndGet();

        if (inventado.pedidasDeChunk() > 0) {
            CHUNKS_PEDIDOS.addAndGet(inventado.pedidasDeChunk());
        }

        if (decisiones.isEmpty()) {
            return;
        }

        PREDICHAS.addAndGet(decisiones.size());

        List<ArbolesGpu.Peticion> peticiones = new ArrayList<>(decisiones.size());

        for (ArbolesConector.Decision d : decisiones) {
            peticiones.add(d.peticion());
        }

        List<List<ArbolGenerador.Bloque>> bloques = null;

        try {
            bloques = ArbolesGpu.producirDirecto(peticiones);
        } catch (Throwable t) {
            bloques = null;
        }

        if (bloques == null || bloques.size() != peticiones.size()) {
            // Sin GPU (o con la GPU enfadada): el ORACULO de CPU. Es la verdad de referencia, solo
            // que mas lenta; para una celda cada tanto es perfectamente pagable. (o_-)
            SIN_GPU.incrementAndGet();
            bloques = new ArrayList<>(peticiones.size());

            for (ArbolesGpu.Peticion p : peticiones) {
                bloques.add(ArbolGenerador.generar(p.semilla(), p.x(), p.y(), p.z(), p.tipo(),
                        p.minX(), p.minY(), p.minZ(), p.maxX(), p.maxY(), p.maxZ()).bloques());
            }
        }

        for (int i = 0; i < bloques.size(); i++) {
            ArbolesConector.Decision d = decisiones.get(i);
            ESCRITAS.addAndGet(escribir(almacen, bloques.get(i), d.tronco(), d.hoja()));
        }
    }

    /**
     * [DELTA] (2026-10-31) ESCRIBE UNA LISTA DE BLOQUES EN EL ALMACEN.
     *
     * <p>El marcador de `ArbolGenerador.Bloque` es 1 = tronco y el resto = hoja; los `BlockState`
     * salen de la decision (que los resolvio del `TreeConfiguration`). Se escribe SIEMPRE en el
     * nivel 0: un arbol es detalle fino, y los mips se construyen despues desde el. (o_-)</p>
     *
     * @return cuantos bloques se escribieron
     */
    static int escribir(Almacen almacen, List<ArbolGenerador.Bloque> bloques,
                        BlockState tronco, BlockState hoja) {
        if (bloques == null || bloques.isEmpty()) {
            return 0;
        }

        int escritos = 0;

        for (ArbolGenerador.Bloque b : bloques) {
            BlockState estado = b.estado() == 1 ? tronco : hoja;

            if (estado == null) {
                continue;
            }

            long p = b.pos();
            int x = ArbolGenerador.desX(p);
            int y = ArbolGenerador.desY(p);
            int z = ArbolGenerador.desZ(p);

            LodSeccion seccion = almacen.seccion(0, x >> 5, y >> 5, z >> 5);

            if (seccion == null) {
                continue;
            }

            seccion.poner(x & LodSeccion.MASCARA, y & LodSeccion.MASCARA, z & LodSeccion.MASCARA,
                    Voxel.deCielo(PaletaLod.id(estado), 0, true));
            escritos++;
        }

        return escritos;
    }

    /**
     * [DELTA] (2026-10-31) EL SUELO DEL NIVEL INVENTADO, LEIDO DEL ALMACEN.
     *
     * <p>`bloque` es directo (voxel -> estado). `altura` recorre la columna hacia abajo hasta el
     * primer voxel que no es aire: es la superficie que el kombinat ya escribio, que es justo la que
     * vanilla tendria en `WORLD_SURFACE_WG` cuando corren las features (los arboles NO entran en ese
     * heightmap). Se cachea por columna porque un modificador la pide varias veces por arbol. (o_-)</p>
     */
    private static NivelSuelto.Suelo sueloDe(Almacen almacen) {
        return new NivelSuelto.Suelo() {

            private final java.util.Map<Long, Integer> alturas = new java.util.HashMap<>();

            @Override
            public int altura(Heightmap.Types tipo, int x, int z) {
                long clave = ((long) x << 32) | (z & 0xFFFFFFFFL);
                Integer cacheada = alturas.get(clave);

                if (cacheada != null) {
                    return cacheada;
                }

                int tope = almacen == null ? 0 : 320;
                int hallada = Integer.MIN_VALUE;

                for (int y = tope; y >= -64; y--) {
                    if (!Voxel.aire(voxel(almacen, x, y, z))) {
                        hallada = y;
                        break;
                    }
                }

                int valor = hallada == Integer.MIN_VALUE ? -64 : hallada;
                alturas.put(clave, valor);

                return valor;
            }

            @Override
            public BlockState bloque(int x, int y, int z) {
                return PaletaLod.estado(Voxel.bloque(voxel(almacen, x, y, z)));
            }
        };
    }

    /** [DELTA] (2026-10-31) El voxel del almacen en una posicion del mundo (AIRE si no hay). (o_-) */
    private static long voxel(Almacen almacen, int x, int y, int z) {
        if (almacen == null) {
            return Voxel.AIRE;
        }

        LodSeccion seccion = almacen.siExiste(0, x >> 5, y >> 5, z >> 5);

        if (seccion == null) {
            return Voxel.AIRE;
        }

        return seccion.obtener(x & LodSeccion.MASCARA, y & LodSeccion.MASCARA, z & LodSeccion.MASCARA);
    }

    /** [DELTA] (2026-10-31) La sonda: QUE corrio, no solo que corrio. (o_-) */
    public static String report() {
        return String.format("arbolesAlmacen=%s celdas=%d predichas=%d escritas=%d sinGpu=%d"
                        + " chunksPedidos=%d fallos=%d",
                ON ? "on" : "off", CELDAS.get(), PREDICHAS.get(), ESCRITAS.get(), SIN_GPU.get(),
                CHUNKS_PEDIDOS.get(), FALLOS.get());
    }
}
