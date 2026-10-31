// [DELTA] (2026-10-30) - Module: neoforge
//
// EL LOD QUE LEE EL ALMACEN. Este fichero cierra A3: hasta hoy el LOD dibujaba mapas de ALTURA
// sacados de chunks ya generados (`LodMotor` -> `LodMalla` -> `SnapshotChunks`), o sea que solo
// sabia dibujar la tapa del terreno y necesitaba que el chunk existiera. Ahora lee VOXELS del
// almacen: cuevas, agua, arboles y paredes, y de celdas que NUNCA fueron un chunk (las pide el
// `Paseador`). (o_O)
//
// POR QUE UNA COLUMNA POR HANDLE: `drawLodCell(handle, baseX, baseZ)` dibuja UNA malla con UN
// origen, asi que el grupo tiene que compartir origen en X/Z. La columna de una seccion (todas sus
// `sy`) lo cumple por construccion, y es la forma natural del terreno: lo que se apila es la altura.
//
// EL ANILLO EMPIEZA EN EL BORDE DE LOS CHUNKS, NO EN LA CAMARA. MEDIDO 30-10 (primera corrida con
// esto cableado): con `desde=0` el LOD se dibujo ENCIMA del terreno real y la captura salio cubierta
// de bloques verdes de 2 bloques con el bosque de verdad detras. El LOD empieza donde acaban los
// chunks; antes de eso el terreno bueno es el de vanilla y taparlo es el peor cambio posible. (x_x)
//
// EL LIMITE NO ES EL RADIO, ES LA ARENA: 16 MB son ~262.000 quads. Se dibuja de cerca a lejos y se
// para cuando el presupuesto se agota, asi que lo que falta es siempre lo de FUERA. Subir de radio
// sin subir de NIVEL no cabe: para eso estan los mips (nivel 2 = 4 bloques por voxel = 4x menos
// geometria), que es el siguiente paso de A3.
//
// SE REMALLA SOLO LO QUE CAMBIO: una columna se identifica por sus secciones y por una FIRMA de su
// contenido (`clave` + `noAire`). Si la firma no cambio, el handle de la arena se REUSA. MEDIDO
// 30-10 sin esto: `ms=110..237` de remallado en el hilo de render cada ~1,7 s, que es un tiron que
// se ve. Con esto, la mayoria de las reconstrucciones solo sueltan y reutilizan handles. (o_-)
package team.visceral.organellium.render.lod;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.Minecraft;

import team.visceral.organellium.worldgen.almacen.Almacen;
import team.visceral.organellium.worldgen.almacen.Deposito;
import team.visceral.organellium.worldgen.almacen.PedidoLod;
import team.visceral.organellium.worldgen.gpu.LodMalla;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.MallaAlmacen;
import team.visceral.organellium.worldgen.lod.PaseadorCeldas;

/**
 * Convierte secciones del almacen en mallas subidas a la arena. Ver la cabecera del fichero.
 */
public final class FuenteAlmacen {

    /**
     * [DELTA] APAGADO por defecto: el camino probado es el de alturas. Se enciende con
     * {@code -Dorganellium.lod.almacen=true} y, cuando este medido y se vea bien, pasa a defecto.
     * (o_-)
     */
    public static final boolean ON =
            !"false".equalsIgnoreCase(System.getProperty("organellium.lod.almacen", "false"));

    /** Radio en SECCIONES del nivel elegido (nivel 1 => 64 bloques por seccion). (o_-) */
    private static final int RADIO = Math.max(0, Integer.getInteger("organellium.lod.almacen.radio", 8));

    /** Nivel de mip que se dibuja. 1 = 2 bloques por voxel (nivel 0 no cabe ni de lejos). (o_-) */
    /**
     * [DELTA] (2026-10-30) EL NIVEL 0 TIENE QUE SER ALCANZABLE. Aqui habia `Math.max(1, ...)`, o sea
     * que `-Dorganellium.lod.almacen.nivel=0` se convertia en 1 **en silencio** y el LOD dibujaba a 2
     * bloques por voxel aunque se pidiera 1. MEDIDO 30-10: la sonda publicaba `nivel=1` con el `-D` a
     * 0, y eso es exactamente la decision D6 (1 bloque por voxel) sin poder ejercerse. El unico nivel
     * que no existe es el negativo: `LodSeccion.bloquesPorVoxel()` es `1 << lvl`, asi que 0 => 1
     * bloque por voxel. (x_x)
     */
    private static final int NIVEL = Math.max(0, Integer.getInteger("organellium.lod.almacen.nivel", 1));

    /** Cada cuantos FRAMES se recoge terreno nuevo, como mucho. 100 ~ 1,7 s a 60 fps. (o_-) */
    private static final int CADA = Math.max(1, Integer.getInteger("organellium.lod.almacen.cada", 100));

    /** Tope de vertices por columna: una columna normal no llega ni a la mitad. (o_-) */
    private static final int MAX_POR_COLUMNA = Integer.getInteger("organellium.lod.almacen.max", 60_000);

    /** Tope TOTAL de vertices: la mitad de la arena, que el resto es del LOD externo. (o_-) */
    private static final int PRESUPUESTO = (int) (LodMalla.ARENA_VERTICES / 2);

    /** Una columna subida: lo mismo que necesita `drawLodCell`. (o_-) */
    public record Pieza(int handle, double baseX, double baseZ, int secciones, int vertices) {
    }

    /** Lo que se recuerda de una columna entre reconstrucciones. (o_-) */
    private record Entrada(int handle, int vertices, long firma, double baseX, double baseZ, int secciones) {
    }

    private static final Map<Long, Entrada> CACHE = new HashMap<>();

    /** [DELTA] Sonda de los bounds de la primera malla. Ver `construir`. (o_-) */
    private static final boolean SONDA = Boolean.getBoolean("organellium.lod.almacen.sonda");
    private static boolean sondaHecha;
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-LodAlmacen");

    /** Sonda. */
    private static int columnas;
    private static int reusadas;
    private static int sinDatos;
    private static int tapadas;
    private static int saltadas;
    private static long ms;
    private static int vertices;

    private static int ultimaSx = Integer.MIN_VALUE;
    private static int ultimaSz = Integer.MIN_VALUE;
    private static int ticks;
    private static Almacen ultimoAlmacen;

    private FuenteAlmacen() {
    }

    /**
     * Toca reconstruir? Al cambiar de seccion, o cada {@link #CADA} frames para recoger lo nuevo.
     * (o_-)
     */
    public static boolean toca() {
        int[] centro = seccionJugador();

        if (centro == null) {
            return false;
        }

        boolean cambio = centro[0] != ultimaSx || centro[1] != ultimaSz;

        if (cambio || ++ticks >= CADA) {
            ultimaSx = centro[0];
            ultimaSz = centro[1];
            ticks = 0;
            return true;
        }

        return false;
    }

    /** La seccion del nivel elegido donde esta el jugador, o null si no hay jugador. (o_-) */
    private static int[] seccionJugador() {
        Minecraft mc = Minecraft.getInstance();

        if (mc.player == null) {
            return null;
        }

        return new int[] {
            LodSeccion.seccionDe(net.minecraft.util.Mth.floor(mc.player.getX()), NIVEL),
            LodSeccion.seccionDe(net.minecraft.util.Mth.floor(mc.player.getZ()), NIVEL),
        };
    }

    /** Chunks por lado de una seccion del nivel elegido: nivel 1 => 4. (o_-) */
    private static int ladoChunks() {
        // [DELTA] (2026-10-30) `4 << (NIVEL - 1)` SE ROMPE CON NIVEL 0. Java evalua el
        // desplazamiento modulo 32, asi que `NIVEL - 1 = -1` es `<< 31`: el resultado desborda a
        // NEGATIVO, `ladoBloques()` da 0 y entonces TODA seccion "cabe dentro del circulo de
        // chunks" => `tapadas=289` de 289 y el LOD no dibuja nada, sin un solo error. MEDIDO 30-10.
        // La forma que vale para los tres niveles: nivel 0 => 2 chunks (32 bloques), 1 => 4 (64),
        // 2 => 8 (128). (x_x)
        return 2 << NIVEL;
    }

    /** Bloques por lado de una seccion del nivel elegido: nivel 1 => 64. (o_-) */
    private static int ladoBloques() {
        return ladoChunks() * 16;
    }

    /**
     * [DELTA] Algo de esta seccion cae FUERA del circulo de chunks?
     *
     * <p>El area de chunks es un circulo de `vista` chunks de radio; las secciones son cuadrados.
     * Filtrar por distancia al CENTRO dejaria fuera secciones cuyo pico exterior sobresale (las
     * diagonales) y eso es un agujero; filtrar por "toda dentro" taparia terreno de vanilla. La
     * regla es la esquina MAS LEJANA: si sobresale, se dibuja. (x_x)</p>
     */
    private static boolean fueraDeLosChunks(int sx, int sz, int lado,
                                            double camX, double camZ, int vistaBloques) {
        double x0 = (double) sx * lado;
        double z0 = (double) sz * lado;
        double x1 = x0 + lado;
        double z1 = z0 + lado;

        double lejos = Math.max(
                Math.max(lejos2(x0, z0, camX, camZ), lejos2(x1, z0, camX, camZ)),
                Math.max(lejos2(x0, z1, camX, camZ), lejos2(x1, z1, camX, camZ)));

        return lejos > (double) vistaBloques * vistaBloques;
    }

    /** Distancia al cuadrado, para no hacer raices en un bucle. (o_-) */
    private static double lejos2(double x, double z, double camX, double camZ) {
        double dx = x - camX;
        double dz = z - camZ;

        return dx * dx + dz * dz;
    }

    /**
     * Construye y SUBE las columnas alrededor del jugador, reusando lo que no cambio.
     *
     * @return las piezas listas para dibujar (puede ser vacia)
     */
    public static List<Pieza> construir() {
        List<Pieza> piezas = new ArrayList<>();
        int[] centro = seccionJugador();

        if (centro == null) {
            return piezas;
        }

        Almacen almacen = Deposito.ver();

        if (almacen == null) {
            return piezas;
        }

        // [DELTA] Si el mundo cambio (otro Almacen), los handles del anterior no valen: se sueltan.
        if (almacen != ultimoAlmacen) {
            for (Entrada e : CACHE.values()) {
                net.vulkanmod.api.CalderaBridge.freeMesh(e.handle());
            }
            CACHE.clear();
            ultimoAlmacen = almacen;
        }

        long t0 = System.nanoTime();
        Minecraft mc = Minecraft.getInstance();

        if (mc.level == null) {
            return piezas;
        }

        int centroSx = centro[0];
        int centroSz = centro[1];

        // La franja de altura del mundo, en secciones del nivel elegido. (o_-)
        int syMin = LodSeccion.seccionDe(mc.level.getMinBuildHeight(), NIVEL);
        int syMax = LodSeccion.seccionDe(mc.level.getMaxBuildHeight() - 1, NIVEL);

        // [DELTA] DONDE EMPIEZA EL LOD: donde ACABAN los chunks, y eso no es un anillo cuadrado.
        // El area de chunks es un CIRCULO de `vista` chunks de radio, y las secciones son cuadrados:
        // filtrar por distancia Chebyshev (`desde = vista/4`) deja fuera secciones que los chunks NO
        // cubren (las diagonales, p.ej. (2,2) con vista 12: su esquina exterior esta a 271 bloques
        // del centro y el circulo acaba en 192) => un AGUJERO en las esquinas del anillo. La regla
        // es por seccion: si alguna parte de ella cae FUERA del circulo de chunks, se dibuja. (x_x)
        int vista = Math.max(1, mc.options.renderDistance().get());
        int vistaBloques = vista * 16;

        // [DELTA] El circulo de chunks se centra en el JUGADOR (es el que carga chunks), no en la
        // camara: en espectador la camara se va y el jugador se queda. (o_-)
        double camX = mc.player.getX();
        double camZ = mc.player.getZ();

        int acumulado = 0;
        int dadas = 0;
        int noCaben = 0;
        int vacias = 0;
        int tapadasLocal = 0;
        reusadas = 0;   // [DELTA] contador POR PASA, no acumulado: si no, la sonda no dice nada (o_-)

        int[] anillo = PaseadorCeldas.anillo(centroSx, centroSz, 0, RADIO);

        // [DELTA] (2026-10-30) EL PEDIDO DE NIVEL 0. Solo tiene sentido a 1 bloque por voxel: se
        // piden las celdas que de verdad se van a dibujar (las de FUERA de los chunks, hasta el
        // presupuesto) para que el deposito no tire su nivel 0. A nivel 1 o mas se pide nada, porque
        // conservar 12,58 MB por celda para no mirarlos seria tirar el presupuesto. (⌒‿⌒)
        Set<Long> pedidas = (NIVEL == 0) ? new HashSet<>() : null;

        for (int i = 0; i < anillo.length; i += 2) {
            if (acumulado >= PRESUPUESTO) {
                break;   // la arena manda: se dejan las de FUERA, nunca las de al lado (o_-)
            }

            int sx = anillo[i];
            int sz = anillo[i + 1];
            long claveColumna = LodSeccion.clave(NIVEL, sx, 0, sz);

            // [DELTA] LAS QUE LOS CHUNKS YA CUBREN ENTERAS NO SE DIBUJAN. Tapar el terreno bueno de
            // vanilla con el LOD es el peor cambio posible: MEDIDO 30-10, con `desde=0` la captura
            // salio cubierta de bloques de 2 bloques con el bosque de verdad detras. (x_x)
            if (!fueraDeLosChunks(sx, sz, ladoBloques(), camX, camZ, vistaBloques)) {
                tapadasLocal++;
                continue;
            }

            // Se pide ANTES de mirar si hay datos: la primera vez no los hay (el deposito acaba de
            // tirarlos), y sin pedirlo antes el pedido no llegaria nunca. (o_-)
            if (pedidas != null) {
                pedidas.add(PedidoLod.claveDeBloque(sx << 5, sz << 5));
            }

            // Se RETIENEN las de la caja 3x3x3 alrededor de la columna: las de la propia columna
            // para dibujar y las vecinas solo para culear los costados. (⌒‿⌒)
            List<LodSeccion> caja = almacen.retenerListas(NIVEL,
                    sx - 1, syMin - 1, sz - 1,
                    sx + 1, syMax + 1, sz + 1);

            try {
                List<LodSeccion> columna = new ArrayList<>(caja.size());

                for (LodSeccion s : caja) {
                    if (s.sx() == sx && s.sz() == sz && s.sy() >= syMin && s.sy() <= syMax) {
                        columna.add(s);
                    }
                }

                if (columna.isEmpty()) {
                    vacias++;
                    continue;
                }

                long firma = firma(columna);
                Entrada vieja = CACHE.get(claveColumna);

                // [DELTA] LA MISMA FIRMA => EL MISMO HANDLE. No se remalla ni se resube: es lo que
                // convierte el tiron de 110-237 ms en casi nada cuando el terreno no cambio. (o_-)
                if (vieja != null && vieja.firma() == firma) {
                    piezas.add(new Pieza(vieja.handle(), vieja.baseX(), vieja.baseZ(),
                            vieja.secciones(), vieja.vertices()));
                    acumulado += vieja.vertices();
                    reusadas++;
                    dadas++;
                    continue;
                }

                if (vieja != null) {
                    net.vulkanmod.api.CalderaBridge.freeMesh(vieja.handle());
                    CACHE.remove(claveColumna);
                }

                LodMalla.Malla malla = MallaAlmacen.construir(columna, caja, MAX_POR_COLUMNA);

                if (malla == null || malla.nVertices() <= 0) {
                    noCaben++;
                    continue;
                }

                int handle = net.vulkanmod.api.CalderaBridge.uploadMesh(
                        malla.vertices(), malla.nVertices(),
                        malla.indices(), malla.nIndices(), true);

                if (handle == 0) {
                    noCaben++;
                    continue;
                }

                double baseX = columna.get(0).origenX();
                double baseZ = columna.get(0).origenZ();

                // [DELTA] (2026-10-30) SONDA DE LOS BOUNDS: si la geometria esta donde creo, estos
                // numeros lo dicen sin adivinar. Se publica UNA vez por pasada (la primera columna)
                // porque lo que se quiere saber es "donde cae la malla", no 19 veces lo mismo. (o_-)
                if (SONDA && !sondaHecha && malla.nVertices() > 0) {
                    sondaHecha = true;
                    java.nio.ByteBuffer vb = malla.vertices();
                    float x0 = Float.MAX_VALUE;
                    float x1 = -Float.MAX_VALUE;
                    float y0 = Float.MAX_VALUE;
                    float y1 = -Float.MAX_VALUE;
                    float z0 = Float.MAX_VALUE;
                    float z1 = -Float.MAX_VALUE;
                    for (int v = 0; v < malla.nVertices(); v++) {
                        int o = v * MallaAlmacen.BYTES_VERTICE;
                        float vx = vb.getFloat(o);
                        float vy = vb.getFloat(o + 4);
                        float vz = vb.getFloat(o + 8);
                        x0 = Math.min(x0, vx);
                        x1 = Math.max(x1, vx);
                        y0 = Math.min(y0, vy);
                        y1 = Math.max(y1, vy);
                        z0 = Math.min(z0, vz);
                        z1 = Math.max(z1, vz);
                    }
                    LOGGER.info("[lod] malla base=({},{}) verts={} localX={}..{} localZ={}..{}"
                                    + " Y={}..{} => mundoX={}..{} mundoZ={}..{}",
                            (int) baseX, (int) baseZ, malla.nVertices(),
                            (int) x0, (int) x1, (int) z0, (int) z1, (int) y0, (int) y1,
                            (int) (baseX + x0), (int) (baseX + x1),
                            (int) (baseZ + z0), (int) (baseZ + z1));
                }

                CACHE.put(claveColumna, new Entrada(handle, malla.nVertices(), firma,
                        baseX, baseZ, columna.size()));
                piezas.add(new Pieza(handle, baseX, baseZ, columna.size(), malla.nVertices()));
                acumulado += malla.nVertices();
                dadas++;
            } finally {
                // SOLTAR SIEMPRE: el desalojo no tira una seccion con refs > 0, y no soltarla es
                // dejarla clavada en el almacen para siempre. (x_x)
                for (LodSeccion s : caja) {
                    s.soltar();
                }
            }
        }

        // [DELTA] (2026-10-30) Se publica UNA vez por pasada (no por columna: cada publicacion copia
        // el conjunto). A partir de aqui el deposito deja de tirar el nivel 0 de estas celdas.
        if (pedidas != null) {
            PedidoLod.publicar(pedidas);
        } else {
            PedidoLod.limpiar();
        }

        // [DELTA] LO QUE SE FUE DEL ANILLO SE SUELTA: un handle que no se dibuja y no se libera es
        // memoria de la arena que nadie puede volver a usar. (x_x)
        int fuera = 0;
        Iterator<Map.Entry<Long, Entrada>> it = CACHE.entrySet().iterator();

        while (it.hasNext()) {
            Map.Entry<Long, Entrada> e = it.next();
            boolean vivo = false;

            for (Pieza p : piezas) {
                if (p.handle() == e.getValue().handle()) {
                    vivo = true;
                    break;
                }
            }

            if (!vivo) {
                net.vulkanmod.api.CalderaBridge.freeMesh(e.getValue().handle());
                it.remove();
                fuera++;
            }
        }

        columnas = dadas;
        sinDatos = vacias;
        saltadas = noCaben;
        tapadas = tapadasLocal;
        ms = (System.nanoTime() - t0) / 1_000_000L;
        vertices = acumulado;

        if (fuera > 0 && piezas.isEmpty()) {
            // Nada que dibujar y todo liberado: es el estado normal al arrancar. (o_-)
            reusadas = 0;
        }

        return piezas;
    }

    /**
     * Firma del contenido de la columna: `clave` y `noAire` de cada seccion. Si cambia, se remalla.
     * No es criptografica: es un detector de "esto se ha vuelto a escribir". (o_-)
     */
    private static long firma(List<LodSeccion> columna) {
        long f = 0x9E3779B97F4A7C15L;

        for (LodSeccion s : columna) {
            f = f * 31L + s.clave();
            f = f * 31L + s.noAire();
        }

        return f;
    }

    /** Linea de sonda: QUE corrio, no solo que corrio. (o_-) */
    public static String report() {
        return String.format(
                "almacen=%s nivel=%d radio=%d columnas=%d reusadas=%d tapadas=%d sinDatos=%d"
                        + " saltadas=%d verts=%d ms=%d",
                ON ? "on" : "off", NIVEL, RADIO, columnas, reusadas, tapadas, sinDatos,
                saltadas, vertices, ms);
    }

    /** Extension real del anillo, en bloques: radio x lado de seccion. (o_-) */
    public static int extensionBloques() {
        return RADIO * ladoBloques();
    }

    /** Vertices de la ultima reconstruccion (para el resumen del renderer). (o_-) */
    public static int ultimosVertices() {
        return vertices;
    }
}
