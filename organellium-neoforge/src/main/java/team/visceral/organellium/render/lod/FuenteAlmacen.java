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
import net.minecraft.util.Mth;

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

    /**
     * [DELTA] (2026-10-31, D1) EL NIVEL MAS FINO Y EL MAS GRUESO QUE SE DIBUJAN. El reparto lo hace
     * {@link #banda}: 0 de cerca (donde se miran los arboles), 1 al medio, 2 al fondo.
     *
     * <p>`organellium.lod.almacen.nivel` pasa a ser el NIVEL MAXIMO: con 1 se dibuja 0 y 1; con 0,
     * solo el 0. (o_-)</p>
     */
    private static final int NIVEL_MAX =
            Math.max(0, Math.min(2, Integer.getInteger("organellium.lod.almacen.nivel", 1)));

    /**
     * [DELTA] (2026-10-31, D1) EL ANCHO DE LAS BANDAS, en bloques, POR ENCIMA DEL BORDE DE LOS
     * CHUNKS.
     *
     * <p><b>BANDA0 = 0 POR DEFECTO, y es a proposito.</b> MEDIDO 31-10 con banda0=64 y nivel<=2: la
     * captura sale HECHA PEDAZOS (`sinDatos=283`, agujeros con cielo en medio). La causa es de
     * diseno, no un bug: las bandas son DISJUNTAS, asi que si el nivel de una banda no tiene datos
     * (el almacen estaba a 255,6 MB de 256 y los 12 niveles 0 se comian 151 MB) queda un HUECO, no
     * un respaldo al nivel de al lado. Un reparto por niveles sin JERARQUIA DE RESPALDO siempre va
     * a hacer eso.</p>
     *
     * <p>Con 0, la banda del nivel 0 queda vacia (todo su rango cae dentro de los chunks y se
     * filtra como `tapadas`) y el dibujo es el de antes: un solo nivel 1. Para probar el reparto:
     * `-Dorganellium.lod.almacen.banda0=64 -Dorganellium.lod.almacen.nivel=2`. (x_x)</p>
     */
    private static final int BANDA0 =
            Math.max(0, Integer.getInteger("organellium.lod.almacen.banda0", 0));

    /** Ancho de la banda del nivel 1, en bloques, DESPUES de la 0. El resto es nivel 2. (o_-) */
    private static final int BANDA1 =
            Math.max(64, Integer.getInteger("organellium.lod.almacen.banda1", 320));

    /**
     * [DELTA] (2026-10-31, D1) TOPE DE CELDAS PEDIDAS A NIVEL 0.
     *
     * <p>Sin tope, una pasada con el almacen vacio recorre el anillo entero (ninguna columna suma
     * vertices porque no hay datos) y pide TODAS sus celdas: 28 celdas x 12,58 MB = **352 MB**. El
     * tope ata la memoria a lo que se puede dibujar de verdad. (x_x)</p>
     *
     * <p>[DELTA] (2026-10-31, M1) **24, era 12.** Los 12 salian de 12,58 MB por celda con un
     * presupuesto de 256 MB (151 MB en 12 celdas). Con la seccion paletizada una celda de nivel 0
     * medida ronda los **2 MB**, asi que 24 caben en ~48 MB de los 512 y cubren la corona entera. El
     * numero viejo dejaba media corona sin nivel 0 y por tanto sin arboles legibles. (o_-)</p>
     */
    private static final int MAX_PEDIDAS =
            Math.max(1, Integer.getInteger("organellium.lod.almacen.pedidas", 24));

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

    /**
     * [DELTA] (2026-10-31, D1) Contadores de la pasada, compartidos por las tres bandas. Eran
     * locales cuando habia un solo nivel; con el reparto por bandas tienen que vivir fuera del
     * bucle. (o_-)
     */
    private static int acumulado;
    private static int dadas;
    private static int noCaben;
    private static int vacias;
    private static int tapadasLocal;

    /**
     * [DELTA] (2026-10-31, D1) Columnas sin datos en NINGUN nivel, ni siquiera subiendo al padre.
     *
     * <p>Es el unico agujero que el respaldo no puede tapar: no hay nada que dibujar. Se publica
     * aparte de `sinDatos` justo para eso, porque antes los dos casos se contaban juntos y no se
     * sabia si faltaba el nivel fino o si faltaba el terreno. (o_-)</p>
     */
    private static int huerfanas;

    // [DELTA] (2026-10-31) DONDE ESTA EL HUECO. La sonda de conteo decia CUANTAS columnas no
    // tienen datos, pero no DONDE: con eso no se puede distinguir "el productor no ha llegado" de
    // "la costura esta mal" de "el LOD dibuja donde el chunk real ya dibujaba". MEDIDO 31-10: el
    // usuario vio un hueco ENTRE el terreno real y el LOD, y con estos contadores se ve si el hueco
    // es de datos (huerfanas) o de cobertura (vacias: el LOD lo tapa y el chunk real NO esta). (o_O)
    private static final int PASO_HIST = 64;
    private static final int BUCKETS = 20;   // hasta 1.280 bloques

    /** Columnas DIBUJADAS por el LOD, por cubo de distancia. (o_) */
    private static final int[] histDibuja = new int[BUCKETS];

    /** Columnas HUERFANAS (el almacen no tiene datos en ningun nivel), por cubo. (o_) */
    private static final int[] histHuerfana = new int[BUCKETS];

    /** Columnas que el LOD NO dibuja porque el chunk real las cubre. (o_) */
    private static final int[] histTapada = new int[BUCKETS];

    /**
     * [DELTA] (2026-10-31) COLUMNAS QUE NADIE DIBUJA: dentro del area de chunks segun la
     * geometria, pero SIN chunk real cargado. Es el hueco literal que se ve en la captura: el LOD
     * las salta (estan "tapadas") y el terreno real no esta, asi que no hay nada ahi. (x_x)
     */
    private static final int[] histVacia = new int[BUCKETS];

    /** Cuantas celdas del anillo quedaron sin nadie que las dibuje. (o_) */
    private static int sinCubrir;

    /** [DELTA] (2026-10-31) Columnas de la banda 0 que TENIAN datos a nivel 0. (o_-) */
    private static int n0Ok;

    /** [DELTA] (2026-10-31) Columnas de la banda 0 que NO los tenian y subieron al padre. (o_-) */
    private static int n0Sube;

    /** [DELTA] (2026-10-31) LA FRONTERA REAL medida (bloques): donde acaban los chunks. (o_-) */
    private static double frontera;

    // [DELTA] (2026-10-31) EL NIVEL POR EL AREA EN PANTALLA.
    //
    // EL FOCAL EN PIXELES: cuantos pixeles mide un bloque a un bloque de distancia. Con 1080p y
    // FOV 70 sale ~1.370 px: a 200 bloques un bloque mide ~7 pixeles (o sea, el nivel 0 se ve), y
    // a 2.000 bloques mide 0,7 (o sea, el nivel 0 NO se ve y hay que subir). OJO: el focal depende
    // de la RESOLUCION y del FOV, asi que el LOD se afina solo con una pantalla mayor. (o_O)
    private static double focalX;
    private static double focalY;

    /** El OJO (la camara), que es de donde sale la proyeccion. No el jugador. (o_-) */
    private static double ojoX;
    private static double ojoY;
    private static double ojoZ;

    /** La cobertura de cada columna (los pixeles que cubre), para el reparto de la arena. (o_-) */
    private static final Map<Long, Double> COBERTURA = new HashMap<>();

    /** [DELTA] (2026-10-31) LA COBERTURA MEDIA de las candidatas (pixeles): para la sonda. (o_-) */
    private static double coberturaMedia;

    /**
     * [DELTA] (2026-10-31) MEDIR EL FOCAL Y EL OJO.
     *
     * <p>El focal sale del FOV vertical de vanilla (que es el que se configura) y del tamano del
     * framebuffer. El ojo es la CAMARA, no el jugador: en espectador la camara se va y el jugador se
     * queda, y el area en pantalla es de la camara. (o_-)</p>
     */
    private static void medirProyeccion(Minecraft mc) {
        int ancho = Math.max(1, mc.getWindow().getWidth());
        int alto = Math.max(1, mc.getWindow().getHeight());

        pantallaAncho = ancho;
        pantallaAlto = alto;
        double fov = Math.max(10.0, Math.min(170.0, mc.options.fov().get()));

        focalY = (alto * 0.5) / Math.tan(Math.toRadians(fov) * 0.5);
        focalX = focalY;   // pixeles cuadrados: el FOV de vanilla es el vertical (o_-)

        try {
            net.minecraft.world.phys.Vec3 p = mc.gameRenderer.getMainCamera().getPosition();
            ojoX = p.x;
            ojoY = p.y;
            ojoZ = p.z;
        } catch (RuntimeException e) {
            // Sin camara (el menu, un test): el ojo es el jugador. (o_-)
            ojoX = mc.player == null ? 0 : mc.player.getX();
            ojoY = mc.player == null ? 0 : mc.player.getY();
            ojoZ = mc.player == null ? 0 : mc.player.getZ();
        }
    }

    /**
     * [DELTA] (2026-10-31) EL NIVEL IDEAL POR LA DENSIDAD DE PIXELES.
     *
     * <p>Un voxel de nivel {@code n} son {@code 2^n} bloques, asi que en pantalla mide
     * {@code 2^n * pixelesPorBloque}. Si mide MAS de un pixel, la resolucion se ve (y el voxel es
     * fino de mas); si mide MENOS de un pixel, la geometria se gasta en algo que no se ve.
     * El nivel ideal es el mas FINO cuyo voxel todavia se ve: {@code ceil(log2(d/focal))}.</p>
     *
     * <p>LA REFERENCIA (Distant Horizons): {@code floor(log_base(distancia / unidad))} con la unidad
     * en bloques (192 por defecto). Lo nuestro es la MISMA formula con la unidad en PIXELES (el
     * focal), asi que:<br>
     * - depende de la RESOLUCION y del FOV (una pantalla 4K afina el LOD solo), y<br>
     * - las ESQUINAS no se degradan de mas: el criterio va con la distancia al voxel, no con el
     * area, asi que una esquina que cubre muchos pixeles no pierde detalle por estar de canto.</p>
     *
     * @param pixelesPorBloque los pixeles que mide un bloque en esa celda
     */
    private static int nivelPorDensidad(double pixelesPorBloque) {
        if (pixelesPorBloque <= 0.0) {
            return NIVEL_MAX;
        }

        // El voxel de nivel n son 2^n bloques y mide 2^n * pixelesPorBloque pixeles. Para que se
        // VEA tiene que medir >= 1: 2^n * p >= 1  =>  n >= -log2(p). O sea, el nivel es una COTA
        // INFERIOR (no se puede usar mas fino que eso: seria geometria invisible). (o_O)
        double n = Math.ceil(-Math.log(pixelesPorBloque) / Math.log(2.0));

        return Math.max(0, Math.min(NIVEL_MAX, (int) n));
    }

    /**
     * [DELTA] (2026-10-31) LA ALTURA DEL TERRENO DE UNA COLUMNA (en bloques).
     *
     * <p>Sin ella no hay distancia real ni escorzo: el espectador va a 180 bloques de altura sobre
     * un terreno que esta a 70, y medir al suelo desde el ojo daria una distancia muy inflada (y
     * por tanto un LOD demasiado tosco). Se busca la seccion mas alta con contenido; el error es
     * el de una seccion (32, 64 o 128 bloques segun el nivel).</p>
     */
    private static int alturaTerreno(Almacen almacen, int nivel, int px, int pz,
                                     int syMin, int syMax) {
        for (int sy = syMax; sy >= syMin; sy--) {
            LodSeccion s = almacen.siExiste(nivel, px, sy, pz);

            if (s != null && s.noAire() > 0) {
                return s.origenY() + LodSeccion.LADO * s.bloquesPorVoxel() - 1;
            }
        }

        return -1;
    }

    /**
     * [DELTA] (2026-10-31) LA COBERTURA DE UNA CELDA: los PIXELES que cubre en pantalla.
     *
     * <p>Es el area proyectada de su huella: {@code L^2 * cos * focalX * focalY / d^2}. El
     * {@code cos} es el escorzo (una celda vista de canto cubre menos pixeles) y por eso una celda
     * lejana no vale lo mismo que una cercana aunque las dos sean grandes.</p>
     *
     * <p>ESTE ES EL DATO QUE REPARTE LA ARENA: con la arena escasa, el nivel fino se gasta en las
     * celdas que MAS pixeles cubren. Es lo que hace que las esquinas (que cubren unIRON de la
     * pantalla) no se degraden.</p>
     */
    private static double coberturaDe(Almacen almacen, int nivel, int px, int pz,
                                      int minY, int maxY) {
        int syMin = LodSeccion.seccionDe(minY, nivel);
        int syMax = LodSeccion.seccionDe(maxY, nivel);
        int altura = alturaTerreno(almacen, nivel, px, pz, syMin, syMax);
        double cy = altura > 0 ? altura : (minY + maxY) * 0.5;

        double L = ladoBloques(nivel);
        double cx = (px + 0.5) * L;
        double cz = (pz + 0.5) * L;
        double dx = cx - ojoX;
        double dy = cy - ojoY;
        double dz = cz - ojoZ;
        double d2 = dx * dx + dy * dy + dz * dz;

        if (d2 < 1.0) {
            return 0.0;
        }

        double d = Math.sqrt(d2);
        double cos = Math.abs(dy) / d;   // el escorzo de una cara horizontal (o_-)

        double area = L * L * cos * focalX * focalY / d2;

        // [DELTA] (2026-10-31) TAPADA POR LA PANTALLA: una celda no puede cubrir mas pixeles que
        // la pantalla tiene. Sin el tope, la cobertura de una celda grande (128x128 bloques a 300
        // de distancia) sale en MILLONES de pixeles (la pantalla tiene 718.000) y la demanda por
        // nivel se infla: el reparto le daba todo el dinero al nivel 1 (que son muchas celdas) y el
        // nivel 0 de la costura se quedaba sin nada (`n0Plan=0`). MEDIDO 31-10. (x_x)
        return Math.min(area, pixelesDePantalla());

    }

    /** [DELTA] (2026-10-31) Los pixeles de la pantalla (el tope de la cobertura). (o_-) */
    private static double pixelesDePantalla() {
        return Math.max(1.0, (double) pantallaAncho * pantallaAlto);
    }

    /** [DELTA] (2026-10-31) El tamaño de la pantalla en pixeles (para el tope de la cobertura). (o_-) */
    private static int pantallaAncho = 1920;
    private static int pantallaAlto = 1080;

    /** [DELTA] (2026-10-31) Columnas de nivel 0 que llegaron al plan de dibujo. (o_-) */
    private static int n0Plan;

    /** [DELTA] (2026-10-31) Columnas de nivel 0 que se comio el CORTE. (o_-) */
    private static int n0Corte;

    /** [DELTA] (2026-10-31) Columnas de nivel 0 que no cupieron en el presupuesto. (o_-) */
    private static int n0Presup;

    /** [DELTA] (2026-10-31) Distancia de la columna mas lejana dibujada en la ultima pasada, en bloques. */
    private static int extensionReal;

    /**
     * [DELTA] (2026-10-31, D1) REPARTO POR NIVEL Y DISTANCIA REAL DE LO DIBUJADO.
     *
     * <p>Existe porque "el LOD se llena de fuera hacia dentro" es una observacion que la vista no
     * distingue de "el LOD dibuja una isla lejana": con estos cuatro numeros se ve cual de las dos
     * es, y a que nivel se esta gastando la arena. (o_-)</p>
     */
    private static final int[] porNivel = new int[3];
    private static int masCerca = Integer.MAX_VALUE;
    private static int masLejos;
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

    /** La seccion del NIVEL MAS FINO donde esta el jugador, o null si no hay jugador. (o_-) */
    private static int[] seccionJugador() {
        Minecraft mc = Minecraft.getInstance();

        if (mc.player == null) {
            return null;
        }

        // Nivel 0: es la rejilla mas fina, asi que es la que mejor detecta que el jugador se movio
        // (es lo unico que usa este metodo: la cadencia de `toca()`). (o_-)
        return new int[] {
            LodSeccion.seccionDe(net.minecraft.util.Mth.floor(mc.player.getX()), 0),
            LodSeccion.seccionDe(net.minecraft.util.Mth.floor(mc.player.getZ()), 0),
        };
    }

    /**
     * Chunks por lado de una seccion del nivel pedido: 0 => 2, 1 => 4, 2 => 8.
     *
     * <p>[DELTA] (2026-10-30) `4 << (NIVEL - 1)` SE ROMPE CON NIVEL 0. Java evalua el
     * desplazamiento modulo 32, asi que `NIVEL - 1 = -1` es `<< 31`: el resultado desborda a
     * NEGATIVO, `ladoBloques()` da 0 y entonces TODA seccion "cabe dentro del circulo de chunks"
     * => `tapadas=289` de 289 y el LOD no dibuja nada, sin un solo error. MEDIDO 30-10.
     * La forma que vale para los tres niveles: `2 << nivel`. (x_x)</p>
     */
    private static int ladoChunks(int nivel) {
        return 2 << nivel;
    }

    /** Bloques por lado de una seccion del nivel pedido: nivel 1 => 64. (o_-) */
    private static int ladoBloques(int nivel) {
        return ladoChunks(nivel) * 16;
    }

    /**
     * [DELTA] (2026-10-31) ¿ESTA LA CELDA CUBIERTA POR CHUNKS REALES?
     *
     * <p><b>LA GEOMETRIA MIENTE.</b> El filtro viejo era un CIRCULO del radio de la vista del
     * cliente ({@code mc.options.renderDistance()}), pero los chunks que hay son los que el
     * SERVIDOR manda: con el servidor en vista 9 y el cliente en 16, el anillo de 144..256 bloques
     * NO TIENE CHUNKS, y el LOD lo daba por cubierto =&gt; <b>un hueco de 64 bloques</b> entre el
     * terreno real y el LOD. MEDIDO 31-10 con el histograma: 54 columnas en 192..256 con `V=54`
     * (nadie las dibuja) y el log del servidor diciendo "Changing view distance to 16, from 9".
     * O sea: la geometria decia "cubierto" y la realidad decia "vacio". (x_x)</p>
     *
     * <p>La regla nueva pregunta a la REALIDAD: se cuentan los chunks CARGADOS de la celda.
     *  - todos cargados: el terreno real la cubre entera, el LOD no la dibuja (nada de doble
     *    dibujo, que es lo que se quiere);
     *  - ninguno cargado: <b>NADIE</b> la dibuja, el LOD la dibuja (se tapa el hueco);
     *  - a medias: gana el lado que mira a la camara; si ese chunk esta, el terreno real gana
     *    (nada de doble dibujo); si no, el LOD dibuja (nada de hueco). (o_O)</p>
     *
     * <p>LA REFERENCIA (Distant Horizons, `LodQuadTree`): DH no resuelve la costura con una
     * geometria, la resuelve porque <b>el LOD fino se extrae del chunk real</b>
     * (`LodDataBuilder.createFromChunk` lee los heightmaps del chunk) y porque dibuja el LOD en su
     * PROPIA textura con un near plane al 90 % de la vista de vanilla: en la franja de solape el LOD
     * queda DETRAS del terreno real en el z-buffer, no encima. Aqui no hay framebuffer propio, asi
     * que el solape se resuelve con la pregunta al chunk real. (o_O)</p>
     */
    private static boolean tapadaPorChunks(Minecraft mc, int sx, int sz, int nc,
                                            double camX, double camZ) {
        return tapadaPorChunks(mc, sx, sz, nc, camX, camZ, chunksCargados(mc, sx, sz, nc));
    }

    /** Igual, con el numero de chunks cargados ya contado (el bucle caliente lo cuenta una vez). (o_-) */
    private static boolean tapadaPorChunks(Minecraft mc, int sx, int sz, int nc,
                                            double camX, double camZ, int cargados) {
        if (cargados == nc * nc) {
            return true;   // el terreno real la cubre ENTERA (o_-)
        }

        if (cargados == 0) {
            return false;  // no hay chunk: NADIE la dibuja (este era el hueco) (x_x)
        }

        return chunkDeLaCamaraCargado(mc, sx, sz, nc, camX, camZ);
    }

    /**
     * [DELTA] (2026-10-31) EL CHUNK DE LA CELDA QUE MIRA A LA CAMARA: el que decide la costura.
     *
     * <p>Cuando la celda esta a medias, la costura la decide el lado que mira al jugador: si ese
     * chunk esta, el terreno real gana (y el LOD no dibuja encima: nada de doble geometria); si no
     * esta, el LOD dibuja (y no queda nada sin dibujar). (o_O)</p>
     */
    private static boolean chunkDeLaCamaraCargado(Minecraft mc, int sx, int sz, int nc,
                                                  double camX, double camZ) {
        if (mc.level == null) {
            return false;
        }

        int cx0 = sx * nc;
        int cz0 = sz * nc;
        int mejorX = cx0;
        int mejorZ = cz0;
        double mejor = Double.MAX_VALUE;

        for (int i = 0; i < nc; i++) {
            for (int j = 0; j < nc; j++) {
                double dx = (cx0 + i + 0.5) * 16.0 - camX;
                double dz = (cz0 + j + 0.5) * 16.0 - camZ;
                double d = dx * dx + dz * dz;

                if (d < mejor) {
                    mejor = d;
                    mejorX = cx0 + i;
                    mejorZ = cz0 + j;
                }
            }
        }

        return mc.level.getChunkSource().hasChunk(mejorX, mejorZ);
    }

    /** Distancia al cuadrado, para no hacer raices en un bucle. (o_-) */
    private static double lejos2(double x, double z, double camX, double camZ) {
        double dx = x - camX;
        double dz = z - camZ;

        return dx * dx + dz * dz;
    }

    /** El cubo del histograma al que cae una distancia (en bloques). (o_-) */
    private static int cubo(double dist) {
        int b = (int) (dist / PASO_HIST);
        return b >= BUCKETS ? BUCKETS - 1 : Math.max(0, b);
    }

    /**
     * [DELTA] (2026-10-31) CUANTOS CHUNKS REALES HAY EN LA CELDA.
     *
     * <p>La celda del LOD a nivel {@code n} cubre {@code nc}x{@code nc} chunks. Se cuentan los que
     * el cliente tiene CARGADOS (no los que la geometria dice que deberia haber): la diferencia
     * entre las dos cosas es justo el hueco que se ve en la captura. (x_x)</p>
     */
    private static int chunksCargados(Minecraft mc, int sx, int sz, int nc) {
        if (mc.level == null) {
            return 0;
        }

        int cx0 = sx * nc;
        int cz0 = sz * nc;
        int n = 0;

        for (int i = 0; i < nc; i++) {
            for (int j = 0; j < nc; j++) {
                if (mc.level.getChunkSource().hasChunk(cx0 + i, cz0 + j)) {
                    n++;
                }
            }
        }

        return n;
    }

    /**
     * [DELTA] (2026-10-31) EL HISTOGRAMA EN UNA LINEA: por cubo de distancia, cuantas columnas se
     * DIBUJAN (D), cuantas NO TIENEN DATOS (H), cuantas tapa el chunk real (T) y cuantas NO DIBUJA
     * NADIE (V). Solo los cubos con algo, para que la linea se lea. (o_O)
     */
    private static String histograma() {
        StringBuilder sb = new StringBuilder();

        for (int b = 0; b < BUCKETS; b++) {
            int d = histDibuja[b];
            int h = histHuerfana[b];
            int t = histTapada[b];
            int v = histVacia[b];

            if (d == 0 && h == 0 && t == 0 && v == 0) {
                continue;
            }

            if (sb.length() > 0) {
                sb.append(' ');
            }

            sb.append(b * PASO_HIST).append('-').append((b + 1) * PASO_HIST)
                    .append(":D").append(d).append("/H").append(h)
                    .append("/T").append(t).append("/V").append(v);
        }

        return sb.length() == 0 ? "hist=vacio" : "hist=" + sb;
    }

    /**
     * Construye y SUBE las columnas alrededor del jugador, reusando lo que no cambio.
     *
     * <p>[DELTA] (2026-10-31, D1) **EL NIVEL ES DEL NODO, NO DEL MODULO.** Antes habia UN `NIVEL`
     * para todo el anillo, y eso obliga a elegir entre ver fino y corto o lejos y grueso: a nivel 1
     * (2 bloques por voxel) un arbol son 2x2 voxeles, o sea UNA BOLITA, y el tronco desaparece bajo
     * el dosel. MEDIDO 31-10: con nivel 1 el bosque se lee como una alfombra verde. A nivel 0 un
     * arbol son ~25 voxeles y se lee como arbol, pero cuesta ~9.800 vertices por columna.
     * Ahora se dibuja en BANDAS por distancia: 0 de cerca, 1 al medio, 2 al fondo. Es la forma de
     * Voxy (`lod-voxy.md` §1.1) sin el area en pantalla todavia. (o_O)</p>
     *
     * @return las piezas listas para dibujar (puede ser vacia)
     */
    public static List<Pieza> construir() {
        List<Pieza> piezas = new ArrayList<>();
        int[] centroBase = seccionJugador();
        Almacen almacen = Deposito.ver();

        if (centroBase == null || almacen == null) {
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

        if (mc.level == null || mc.player == null) {
            return piezas;
        }

        // [DELTA] El circulo de chunks se centra en el JUGADOR (es el que carga chunks), no en la
        // camara: en espectador la camara se va y el jugador se queda. (o_-)
        double camX = mc.player.getX();
        double camZ = mc.player.getZ();

        int vista = Math.max(1, mc.options.renderDistance().get());
        int vistaBloques = vista * 16;

        // Contadores de la pasada (compartidos por los niveles). (o_-)
        acumulado = 0;
        dadas = 0;
        noCaben = 0;
        vacias = 0;
        tapadasLocal = 0;
        huerfanas = 0;
        sinCubrir = 0;
        n0Ok = 0;
        n0Sube = 0;
        n0Plan = 0;
        n0Corte = 0;
        n0Presup = 0;
        java.util.Arrays.fill(histDibuja, 0);
        java.util.Arrays.fill(histHuerfana, 0);
        java.util.Arrays.fill(histTapada, 0);
        java.util.Arrays.fill(histVacia, 0);
        extensionReal = 0;   // [DELTA] (D1) se recalcula en cada pasada, no se hereda la anterior (o_-)
        reusadas = 0;   // POR PASA, no acumulado: si no, la sonda no dice nada (o_-)

        for (int n = 0; n < 3; n++) {
            porNivel[n] = 0;
        }

        masCerca = Integer.MAX_VALUE;
        masLejos = 0;

        // El pedido de nivel 0 es UNO para toda la pasada (el deposito conserva las celdas que el
        // LOD dibuja a 1 bloque por voxel). (o_-)
        Set<Long> pedidas = new HashSet<>();

        // [DELTA] (2026-10-31, D1) EL PLAN: que columna se dibuja a que nivel, ya resuelto el
        // respaldo Y el presupuesto. Antes esto era un bucle por bandas que dibujaba y decidia a la
        // vez, y por eso un nivel sin datos dejaba un AGUJERO en vez de bajar al padre. (o_O)
        List<Long> plan = planificar(almacen, mc, camX, camZ, vistaBloques, pedidas);

        // El plan viene de CERCA A LEJOS (nivel mas fino primero, anillos ascendentes) y ya viene
        // RECORTADO al presupuesto de cada nivel, asi que aqui solo se dibuja. El tope global queda
        // como red de seguridad: si una malla sale mucho mas cara que su estimacion, se corta. (o_-)
        for (long k : plan) {
            if (acumulado >= PRESUPUESTO) {
                break;
            }

            int nivel = LodSeccion.nivelDeClave(k);

            dibujarColumna(nivel, LodSeccion.sxDeClave(k), LodSeccion.szDeClave(k),
                    piezas, almacen, mc, camX, camZ);
        }

        // [DELTA] (2026-10-31, D1) LA EXTENSION REAL la calcula `dibujarColumna` al subir cada
        // columna, porque el CENTRO depende del nivel: +16 en una de nivel 0 y +64 en una de nivel
        // 2. Con un desplazamiento fijo, el anillo de fondo se quedaba corto y la niebla cerraba
        // antes de donde acaba la geometria. (x_x)

        // [DELTA] (2026-10-30) Se publica UNA vez por pasada (no por columna: cada publicacion copia
        // el conjunto). A partir de aqui el deposito deja de tirar el nivel 0 de estas celdas.
        PedidoLod.publicar(pedidas);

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
     * [DELTA] (2026-10-31, D1) EL REPARTO DEL PRESUPUESTO ENTRE BANDAS, en porcentaje.
     *
     * <p>SIN ESTO EL NIVEL 0 SE COME TODO: una columna de nivel 0 gasta ~9.800 vertices y las de
     * cerca son las primeras del anillo, asi que sin tope el nivel 0 llenaba la arena y no quedaba
     * nada para el fondo => se perdia la distancia que D1 viene a arreglar. (x_x)</p>
     */
    private static final int[] REPARTO = {45, 30, 25};

    /**
     * [DELTA] (2026-10-31) EL RADIO DEL ANILLO QUE LA ARENA PUEDE PAGAR.
     *
     * <p>El anillo del LOD son las columnas del nivel mas grueso que caben en la arena: con el radio
     * de antes (8) el anillo costaba el 413 % del presupuesto y el 75 % se quedaba sin dibujar
     * (los huecos). Ver el comentario del plan. (o_O)</p>
     */
    private static int radioQuePagaLaArena() {
        final int costeGrueso = 5_000;   // el coste tipico de una columna del nivel mas grueso
        double columnas = Math.sqrt((double) PRESUPUESTO / costeGrueso);
        int radio = (int) Math.floor((columnas - 1.0) / 2.0);
        return Math.max(1, radio);
    }

    /**
     * [DELTA] (2026-10-31) LA FRONTERA REAL: donde se acaban los chunks de verdad.
     *
     * <p>La banda del nivel 0 tiene que empezar donde acaba el terreno real (la costura), no en el
     * radio de la vista: con la vista del cliente (256 bloques) y el servidor en 9-10 chunks, la
     * banda "0..256" estaba ENTERA bajo los chunks =&gt; el nivel 0 no se usaba NUNCA y el LOD
     * arrancaba en nivel 1 (2 bloques) justo donde empieza el terreno real. MEDIDO 31-10:
     * `porNivel=0/8/23` (CERO columnas de nivel 0).</p>
     *
     * <p>LA REFERENCIA (Distant Horizons): el nivel lo decide la distancia con la formula
     * {@code floor(log_base(distancia / unidad))} y su "unidad" por defecto son 192 bloques, o sea
     * el LOD fino llega HASTA el borde del terreno real y no se queda en una franja fina pegada a
     * el jugador. Aqui la unidad no se puede fijar a mano (el borde depende de lo que mande el
     * servidor), asi que se MIDE. (o_O)</p>
     *
     * <p>Se mide como la distancia del primer anillo SIN chunk: el mas cercano. Es una
     * aproximacion (el area de chunks es un cuadrado, no un circulo: en los ejes el borde esta
     * antes que en las diagonales), pero para lo que hace — anclar la banda fina a la costura —
     * basta, y el error se ve en la captura. (o_-)</p>
     */
    private static double medirFrontera(Minecraft mc, double camX, double camZ, int vistaBloques) {
        int lado = ladoBloques(0);
        int nc = ladoChunks(0);
        int centroSx = LodSeccion.seccionDe(Mth.floor(camX), 0);
        int centroSz = LodSeccion.seccionDe(Mth.floor(camZ), 0);

        // Un anillo un poco mas grande que la vista: si el area esta entera cubierta, la frontera
        // es la propia vista (no hay hueco) y el LOD no tiene nada que tomar. (o_-)
        int radio = Math.max(1, (vistaBloques / lado) + 2);
        int[] anillo = PaseadorCeldas.anillo(centroSx, centroSz, 0, radio);
        double mejor = Double.MAX_VALUE;

        for (int i = 0; i < anillo.length; i += 2) {
            int sx = anillo[i];
            int sz = anillo[i + 1];

            if (tapadaPorChunks(mc, sx, sz, nc, camX, camZ)) {
                continue;   // el terreno real cubre esta columna (o_-)
            }

            double cx = (sx + 0.5) * lado;
            double cz = (sz + 0.5) * lado;
            double d = Math.hypot(cx - camX, cz - camZ);

            if (d < mejor) {
                mejor = d;
            }
        }

        return mejor == Double.MAX_VALUE ? vistaBloques : mejor;
    }

    /**
     * [DELTA] (2026-10-31, D1) EL PLAN DE LA PASADA: que columna se dibuja a que nivel.
     *
     * <p><b>EL PROBLEMA QUE RESUELVE.</b> Las bandas son DISJUNTAS: el nivel 0 dibuja de `borde` a
     * `borde+BANDA0`, el 1 de ahi a `+BANDA1`, el 2 el resto. Si el nivel de una banda NO tiene
     * datos (el almacen estaba lleno y tiro el nivel 0 de esa celda) el reparto deja un AGUJERO, no
     * un respaldo. MEDIDO 31-10 con banda0=64: `sinDatos=283` y la captura hecha pedazos, con cielo
     * en medio del terreno. (x_x)</p>
     *
     * <p><b>LA REGLA.</b> La banda dice el nivel OBJETIVO por distancia; si ese nivel no tiene datos
     * se sube al PADRE hasta encontrar uno que si. Nunca se baja a un hijo: los mips se construyen
     * del hijo al padre, asi que un padre sin datos tampoco tiene hijos con datos, y bajar seria
     * pagar mas geometria para nada. (o_-)</p>
     *
     * <p><b>Y EL CORTE.</b> Subir al padre hace que dos columnas vecinas puedan acabar en niveles
     * distintos, y entonces la malla del padre CUBRE el area del hijo: geometria duplicada y
     * z-fighting. {@link #cortar} lo arregla. El mas grueso gana, que es la regla de Voxy ("el padre
     * solo se salta si los cuatro hijos estan completos"). (o_O)</p>
     *
     * @return las claves `LodSeccion.clave(nivel, sx, 0, sz)` de lo que se dibuja, de CERCA A LEJOS
     */
    /**
     * [DELTA] (2026-10-31) ¿ESTA EL GRUPO ENTERO A ESTE NIVEL?
     *
     * <p>Un nodo del LOD cubre la huella de sus hijos: si el padre se dibuja, su malla tapa el area
     * del hijo (dos veces la misma cara, z-fighting). Por eso el nivel tiene que ser una propiedad
     * del GRUPO, no de la columna: o el grupo entero va a este nivel, o el grupo entero sube al
     * padre.</p>
     *
     * <p>LA REFERENCIA (Distant Horizons): el nivel lo decide la DISTANCIA, asi que todos los nodos
     * de la misma zona tienen el mismo nivel y no hay nada que cortar. Nosotros lo decidimos por los
     * DATOS (sube hasta que encuentra), y ahi se mezclan niveles dentro del mismo grupo: MEDIDO
     * 31-10, `n0Ok=70` columnas con datos a nivel 0 y `n0Sube=139` que subieron, y el corte se
     * comia las 70 =&gt; solo se dibujaban 13 a nivel 0 (y el LOD arrancaba en 2 bloques, que es
     * justo lo que reporto el General). (x_x)</p>
     */
    private static boolean grupoCompleto(Almacen almacen, int nivel, int px, int pz,
                                          int syMin, int syMax) {
        if (nivel >= NIVEL_MAX) {
            return true;   // no hay padre: no hay grupo que subir (o_-)
        }

        int padreX = px >> 1;
        int padreZ = pz >> 1;

        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                if (!almacen.hayColumna(nivel, (padreX << 1) + dx, (padreZ << 1) + dz, syMin, syMax)) {
                    return false;
                }
            }
        }

        return true;
    }

    /**
     * [DELTA] (2026-10-31) EL PLAN: EL NIVEL LO DECIDE LA PANTALLA.
     *
     * <p><b>EL CAMBIO (lo pidio el General el 31-10).</b> El nivel se decideia por la DISTANCIA
     * (en bandas) y eso hacia dos cosas malas: las esquinas —que cubren un cuarto de la pantalla—
     * se degradaban como si fueran lejanas, y la banda fina acababa ENTERA bajo los chunks (MEDIDO:
     * `porNivel=0/8/23`, CERO columnas de nivel 0).</p>
     *
     * <p><b>AHORA</b>: un SOLO anillo (la granularidad mas fina) y cada celda elige su nivel por la
     * DENSIDAD DE PIXELES (un voxel tiene que medir al menos un pixel). El reparto de la arena lo
     * decide la COBERTURA (los pixeles que cubre cada celda): el nivel fino se gasta donde se ve.
     * (o_O)</p>
     *
     * <p>LA REFERENCIA: Distant Horizons usa {@code floor(log_base(distancia / unidad))} con la
     * unidad en BLOQUES (192). La nuestra es la misma formula con la unidad en PIXELES (el focal),
     * asi que depende de la resolucion y del FOV, y las esquinas no pierden detalle por estar de
     * canto (el criterio va con la distancia al voxel, no con el area).</p>
     */
    private static List<Long> planificar(Almacen almacen, Minecraft mc, double camX, double camZ,
                                         int vistaBloques, Set<Long> pedidas) {
        Set<Long> elegidas = new java.util.LinkedHashSet<>();
        COBERTURA.clear();

        int minY = mc.level.getMinBuildHeight();
        int maxY = mc.level.getMaxBuildHeight() - 1;

        // [DELTA] (2026-10-31) LA FRONTERA, MEDIDA: el alcance del LOD empieza donde acaban los
        // chunks de verdad, no en la vista del cliente. (o_O)
        frontera = medirFrontera(mc, camX, camZ, vistaBloques);

        // [DELTA] (2026-10-31) LA PROYECCION: el focal (pixeles por bloque) y el ojo. (o_O)
        medirProyeccion(mc);

        int lado = ladoBloques(0);
        int nc = ladoChunks(0);
        int syMin0 = LodSeccion.seccionDe(minY, 0);
        int syMax0 = LodSeccion.seccionDe(maxY, 0);
        int centroSx = LodSeccion.seccionDe(Mth.floor(camX), 0);
        int centroSz = LodSeccion.seccionDe(Mth.floor(camZ), 0);

        // [DELTA] (2026-10-31) EL RADIO DEL ANILLO, LO QUE LA ARENA PUEDE PAGAR.
        //
        // MEDIDO 31-10: con el anillo entero (RADIO=8 del nivel mas grueso = 17x17 = 289 columnas)
        // a 5.000 vertices cada una, el anillo cuesta 1.445.000 vertices y la arena del LOD son
        // 349.050: **se paga el 413 %**. O sea: el 75 % del anillo se queda SIN DIBUJAR (los huecos
        // de la captura) y lo que si cabe son mesetas sueltas: de ahi el aspecto de "buggeado".
        //
        // El radio sale del presupuesto (y no al reves): lo que la arena paga, reaches. Con la arena
        // actual salen 49 columnas (radio 3 del nivel 2) = 384 bloques de alcance, COBIERTOS
        // enteros por el nivel grueso, y el resto de la arena para el nivel fino de la costura.
        int radioNivel = radioQuePagaLaArena();
        int radio = radioNivel * (1 << NIVEL_MAX);

        int[] anillo = PaseadorCeldas.anillo(centroSx, centroSz, 0, radio);

        for (int i = 0; i < anillo.length; i += 2) {
            int sx = anillo[i];
            int sz = anillo[i + 1];

            double cx = (sx + 0.5) * lado;
            double cz = (sz + 0.5) * lado;
            double dist = Math.hypot(cx - camX, cz - camZ);

            // [DELTA] (2026-10-31) LA COBERTURA LA DECIDE LA REALIDAD, NO LA GEOMETRIA. Ver
            // `tapadaPorChunks`: con el circulo de la vista del cliente el LOD daba por cubierto un
            // anillo de 64 bloques que el servidor NO habia enviado => un hueco entre el terreno
            // real y el LOD. MEDIDO 31-10: `V54` (54 columnas sin nadie que las dibuje). (x_x)
            int cargados = chunksCargados(mc, sx, sz, nc);
            boolean tapada = tapadaPorChunks(mc, sx, sz, nc, camX, camZ, cargados);

            if (tapada) {
                tapadasLocal++;
                histTapada[cubo(dist)]++;
                continue;
            }

            if (cargados == 0) {
                // [DELTA] NADIE MAS DIBUJA ESTA COLUMNA (no hay chunk real): el LOD toma el relevo.
                // Antes esto se llamaba "tapada" y el terreno no aparecia. (o_O)
                sinCubrir++;
                histVacia[cubo(dist)]++;
            }

            // [DELTA] (2026-10-31) LA ALTURA DEL TERRENO: sin ella la distancia y el escorzo estan
            // mal (el espectador va a 180 bloques de altura sobre un terreno que esta a 70). (o_O)
            int altura = alturaTerreno(almacen, 0, sx, sz, syMin0, syMax0);
            double cy = altura > 0 ? altura : (minY + maxY) * 0.5;

            double dx = cx - ojoX;
            double dy = cy - ojoY;
            double dz = cz - ojoZ;
            double d = Math.sqrt(dx * dx + dy * dy + dz * dz);

            if (d < 1.0) {
                continue;
            }

            // [DELTA] (2026-10-31) EL NIVEL POR LA DENSIDAD DE PIXELES: el mas fino cuyo voxel
            // todavia se ve. (o_O)
            int objetivo = nivelPorDensidad(focalX / d);

            // Se pide ANTES de mirar si hay datos: la primera vez no los hay (el deposito acaba de
            // tirarlos) y sin pedirlo antes el pedido no llegaria nunca. Solo el nivel 0: es el
            // unico que el deposito tira por defecto. (o_-)
            if (objetivo == 0 && pedidas.size() < MAX_PEDIDAS) {
                pedidas.add(PedidoLod.claveDeBloque(sx * lado, sz * lado));
            }

            // [DELTA] (2026-10-31) EL PRIMER NIVEL QUE SE VE Y TIENE DATOS. Se empieza en el mas
            // fino y se sube, pero NO se puede quedar mas fino que `objetivo` (ahi el detalle ya no
            // se ve y la arena hace falta mas cerca). Y el grupo entero o nada. (o_O)
            int n = 0;
            int px = sx;
            int pz = sz;

            while (n <= NIVEL_MAX) {
                int syMin = LodSeccion.seccionDe(minY, n);
                int syMax = LodSeccion.seccionDe(maxY, n);

                if (n >= objetivo
                        && almacen.hayColumna(n, px, pz, syMin, syMax)
                        && grupoCompleto(almacen, n, px, pz, syMin, syMax)) {
                    break;
                }

                n++;
                px >>= 1;
                pz >>= 1;
            }

            if (n > NIVEL_MAX) {
                // No hay datos en NINGUN nivel: esto si es un agujero, y se publica. (o_-)
                huerfanas++;
                histHuerfana[cubo(dist)]++;
                continue;
            }

            // [DELTA] (2026-10-31) ¿ACABO EN NIVEL 0? (la sonda distingue "no hay data" de "el
            // nivel 0 no se ve ahi" de "el corte se lo comio"). (o_O)
            if (n == 0) {
                n0Ok++;
            } else {
                n0Sube++;
            }

            histDibuja[cubo(dist)]++;

            long clave = LodSeccion.clave(n, px, 0, pz);
            elegidas.add(clave);
            COBERTURA.put(clave, coberturaDe(almacen, n, px, pz, minY, maxY));
        }

        // [DELTA] (2026-10-31) LA COBERTURA MEDIA (para la sonda: sin numero no se sabe si el
        // reparto por pixeles esta haciendo algo). (o_O)
        double suma = 0;
        for (double c : COBERTURA.values()) {
            suma += c;
        }
        coberturaMedia = COBERTURA.isEmpty() ? 0 : suma / COBERTURA.size();

        return presupuestar(almacen, mc, elegidas, camX, camZ, vistaBloques);
    }

    /**
     * [DELTA] (2026-10-31, D1) EL PRESUPUESTO DE LA ARENA, ANTES DEL CORTE Y CON RESPALDO.
     *
     * <p><b>EL BUG QUE ESTO ARREGLA (medido 31-10).</b> El corte quitaba el padre porque el hijo
     * estaba en el plan, y despues el bucle de dibujo descartaba el hijo al agotarse el tope de su
     * nivel. Ese trozo de terreno no lo dibujaba NADIE: ni el hijo (descartado) ni el padre (ya
     * quitado por el corte). MEDIDO en la captura: el LOD salia como un anillo SUELTO a media
     * distancia, con el hueco pegado a los chunks. (x_x)</p>
     *
     * <p><b>LA REGLA.</b> Lo que no cabe en su nivel **baja al padre**, y el corte hace el resto
     * (el padre tapa a los hermanos que si cabian). Se pierde detalle donde no hay arena; no se
     * pierde TERRENO. El coste se estima con el de la pasada anterior (la `CACHE` ya lo guarda);
     * sin historial se usa el medido por nivel. (o_O)</p>
     *
     * <p><b>TRES TRAMPAS QUE COSTARON DOS CAPTURAS (medidas 31-10)</b>: (1) los PADRES van ANTES que
     * los candidatos propios del nivel, porque estan mas CERCA y si el presupuesto se acaba lo que
     * se pierde tiene que ser lo de fuera (sin esto los padres del nivel 0 acabaron en el 2 y el
     * nivel 1 solo dibujo 3 columnas); (2) al subir de nivel hay que volver a preguntar si el area
     * cae ENTERA dentro de los chunks, porque el padre es mas grueso y puede estar tapado por
     * vanilla; (3) al subir de nivel los DATOS no estan garantizados — el mip puede no existir
     * todavia —, asi que se comprueba `hayColumna` en el nivel de destino. (x_x)</p>
     */
    /**
     * [DELTA] (2026-10-31) EL PRESUPUESTO DE LA ARENA, POR COBERTURA (los pixeles, no la distancia).
     *
     * <p><b>EL CAMBIO.</b> Antes el presupuesto se repartia por NIVEL con un reparto fijo
     * ({@code REPARTO = {45, 30, 25}}: el 45 % para el nivel 0, el 30 % para el 1...). O sea, la
     * arena se gastaba por una regla ciega que no tenia nada que ver con lo que se ve. Ahora se
     * gasta en las celdas que <b>MAS PIXELES CUBREN</b>: la cobertura es el area proyectada de la
     * huella de la celda ({@code L^2 * cos * focalX * focalY / d^2}).</p>
     *
     * <p><b>POR QUE ESTO ES LO QUE EL GENERAL PIDIO (31-10).</b> Las esquinas de la pantalla
     * cubren un cuarto de la pantalla: con el reparto por nivel caia en el nivel 2 por el mero hecho
     * de estar lejos, y se veia feisimo. Con la cobertura, la esquina compite por la arena con su
     * peso real en pixeles.</p>
     *
     * <p><b>EL DETALLE QUE IMPORTA: LA PRIORIDAD ES POR BLOQUE DE LA CELDA BASE.</b> Un padre y sus
     * hijos cubren el MISMO terreno, asi que su prioridad por bloque es igual; el desempate por el
     * orden de insercion hace que se dibuje primero el HIJO (el mas fino) y solo si no cabe el
     * PADRE (mas barato, mas tosco). Sin esto, el padre (4 veces mas pixeles) se drew primero y el
     * corte se comia a los hijos: se pagaba el padre y se dibujaba el tosco. (x_x)</p>
     *
     * <p>Se mantiene el respaldo: lo que no cabe <b>baja al padre</b>, de modo que no se pierde
     * TERRENO, solo detalle. Y el corte final quita la doble geometria.</p>
     */
    /**
     * [DELTA] (2026-10-31) EL PRESUPUESTO DE LA ARENA, REPARTIDO POR LA DEMANDA (los pixeles).
     *
     * <p><b>EL CAMBIO.</b> Antes el presupuesto se repartia por NIVEL con un reparto fijo
     * ({@code REPARTO = {45, 30, 25}}: el 45 % para el nivel 0, el 30 % para el 1...). Con el nivel
     * decidido por la pantalla, ese reparto a ciegas es doblemente malo: (a) no tiene nada que ver
     * con lo que se ve, y (b) MEDIDO 31-10, el nivel 0 se comia el 100 % de la arena
     * ({@code porNivel=33/2/1}: 33 columnas finas y solo 3 en todo el fondo) y el LOD se quedaba
     * con el ALCANCE en 267 bloques, con el horizonte en el vacio.</p>
     *
     * <p><b>AHORA: LA DEMANDA.</b> Cada nivel pide los pixeles que pide (la cobertura de sus
     * columnas) y la arena se reparte en esa proporcion. Con eso el fondo (que pide pocos pixeles
     * POR COLUMNA pero son muchas) recibe su parte y el LOD vuelve a llegar lejos, sin que la
     * costura pierda el detalle fino.</p>
     *
     * <p>Dentro de cada nivel, el orden es por COBERTURA (la celda que mas pixeles cubre va
     * primero): la distancia no es lo que se ve, los pixeles si.</p>
     *
     * <p>Se mantiene el respaldo: lo que no cabe <b>baja al padre</b> (se pierde detalle, no
     * terreno) y el corte final quita la doble geometria.</p>
     */
    private static List<Long> presupuestar(Almacen almacen, Minecraft mc, Set<Long> candidatas,
                                           double camX, double camZ, int vistaBloques) {
        // [DELTA] Coste tipico por columna cuando no hay historial. MEDIDO 31-10 con el greedy:
        // nivel 0 ~9.800, nivel 1 ~7.700, nivel 2 ~5.000. (o_-)
        final int[] tipico = {9_800, 7_700, 5_000};

        Set<Long> plan = new java.util.LinkedHashSet<>();
        long[] gastado = new long[3];
        long gastadoTotal = 0;

        // [DELTA] (2026-10-31) LA DEMANDA DE CADA NIVEL: los pixeles que pide. (o_O)
        double[] demanda = new double[3];
        double total = 0;

        for (long k : candidatas) {
            int n = Math.min(LodSeccion.nivelDeClave(k), 2);
            double c = COBERTURA.getOrDefault(k, 0.0);
            demanda[n] += c;
            total += c;
        }

        if (total <= 0.0) {
            total = 1.0;
        }

        // [DELTA] (2026-10-31) LAS COLAS POR NIVEL, ordenadas por cobertura (la mas grande
        // primero). (o_O)
        List<Candid>[] colas = new List[3];

        for (int n = 0; n < 3; n++) {
            colas[n] = new ArrayList<>();
        }

        for (long k : candidatas) {
            int n = Math.min(LodSeccion.nivelDeClave(k), 2);
            colas[n].add(new Candid(k, prioridad(k), 0));
        }

        for (int n = 0; n < 3; n++) {
            colas[n].sort(POR_PRIORIDAD);
        }

        // [DELTA] (2026-10-31) EL REPARTO: EL NIVEL MAS GRUESO SE LLEVA EXACTAMENTE LO QUE CUESTA
        // CUBRIR EL ANILLO, y el resto se reparte entre los finos por la demanda.
        //
        // POR QUE (MEDIDO 31-10): con el reparto por demanda a secas, el nivel grueso se llevaba su
        // parte de los pixeles y el anillo se quedaba SIN CUBRIR (los huecos de la captura: el 75 %
        // del anillo no cabia). El anillo tiene que estar CUBIERTO por el nivel grueso (que es
        // barato: 5.000 vertices por 128x128 bloques) y el dinero que sobra se gasta en el detalle
        // fino de la costura.
        long[] tope = new long[3];
        int radioNivel = radioQuePagaLaArena();
        long costeAnillo = (long) (2 * radioNivel + 1) * (2 * radioNivel + 1) * 5_000L;
        long paraGrueso = Math.min(PRESUPUESTO, costeAnillo);

        tope[2] = paraGrueso;

        long resto = PRESUPUESTO - paraGrueso;
        double demandaFina = demanda[0] + demanda[1];

        // [DELTA] (2026-10-31) EL NIVEL 0 (la costura) SE LLEVA LA MITAD DEL SOBRANTE, y el 1\n        // el resto. La demanda por pixeles ya no vale para repartir entre finos: el nivel 1 son\n        // MUCHAS celdas (las que subieron porque no hay data de nivel 0) y se lleva todo. La\n        // costura es la que el General ve, y la del medio puede esperar al nivel 2 (que es barato).\n        tope[0] = resto / 2;\n        tope[1] = resto - tope[0];

        int[] secuencia = {0};

        for (int n = 0; n <= NIVEL_MAX; n++) {
            int idx = Math.min(n, 2);
            long topeNivel = tope[idx];

            for (Candid cand : colas[idx]) {
                long k = cand.clave();

                if (plan.contains(k)) {
                    continue;
                }

                int nl = LodSeccion.nivelDeClave(k);
                int sx = LodSeccion.sxDeClave(k);
                int sz = LodSeccion.szDeClave(k);

                if (tapadaPorChunks(mc, sx, sz, ladoChunks(nl), camX, camZ)) {
                    continue;   // vanilla ya lo cubre entero (o_-)
                }

                if (!almacen.hayColumna(nl, sx, sz,
                        LodSeccion.seccionDe(mc.level.getMinBuildHeight(), nl),
                        LodSeccion.seccionDe(mc.level.getMaxBuildHeight() - 1, nl))) {
                    // Subir de nivel no garantiza datos: el mip puede no existir todavia. (o_-)
                    subir(almacen, k, nl, mc, camX, camZ, vistaBloques, colas, secuencia);
                    continue;
                }

                Entrada cacheada = CACHE.get(k);
                int coste = cacheada != null && cacheada.vertices() > 0
                        ? cacheada.vertices()
                        : tipico[Math.min(nl, 2)];

                if (gastado[idx] + coste <= topeNivel && gastadoTotal + coste <= PRESUPUESTO) {
                    gastado[idx] += coste;
                    gastadoTotal += coste;
                    plan.add(k);

                    if (nl == 0) {
                        n0Plan++;
                    }
                } else {
                    if (nl == 0) {
                        n0Presup++;
                    }

                    // No cabe aqui: el PADRE dibuja esta area (mas grueso, menos detalle, sin hueco).
                    subir(almacen, k, nl, mc, camX, camZ, vistaBloques, colas, secuencia);
                }
            }
        }

        return cortar(plan, NIVEL_MAX);
    }

    /**
     * [DELTA] (2026-10-31) UNA CANDIDATA DEL REPARTO: la clave, su prioridad y su orden de llegada.
     *
     * <p>El orden es el desempate: un padre y sus hijos tienen la MISMA prioridad (cubren el mismo
     * terreno) y el que se inserto primero es el hijo, que es el mas fino. (o_O)</p>
     */
    private record Candid(long clave, double prioridad, int orden) {
    }

    /** [DELTA] (2026-10-31) El comparador: primero la cobertura, luego el orden de llegada. (o_-) */
    private static final java.util.Comparator<Candid> POR_PRIORIDAD = (a, b) -> {
        int c = Double.compare(b.prioridad(), a.prioridad());
        return c != 0 ? c : Integer.compare(a.orden(), b.orden());
    };

    /**
     * [DELTA] (2026-10-31) LA PRIORIDAD DE UNA COLUMNA: los pixeles que cubre POR BLOQUE BASE.
     *
     * <p>Por bloque base (y no la cobertura entera) para que un padre y sus hijos valgan lo mismo:
     * cubren el mismo terreno. (o_O)</p>
     */
    private static double prioridad(long clave) {
        int n = LodSeccion.nivelDeClave(clave);
        double cob = COBERTURA.getOrDefault(clave, 0.0);
        return cob / Math.pow(4.0, n);
    }

    /**
     * [DELTA] (2026-10-31) UNA CANDIDATA DEL REPARTO: la clave, su prioridad y su orden de llegada.
     *
     * <p>El orden es el desempate: un padre y sus hijos tienen la MISMA prioridad (cubren el mismo
     * terreno) y el que se inserto primero es el hijo, que es el mas fino. (o_O)</p>
     */

    /**
     * [DELTA] (2026-10-31, D1) Deja esta columna al primer nivel MAS GRUESO que tenga datos.
     *
     * <p>No basta con `n + 1`: los mips se construyen por celda y el padre puede no existir
     * todavia, asi que se sube hasta encontrar uno que si. Si no hay ninguno, es una huerfana y se
     * publica. (o_-)</p>
     */
    /**
     * [DELTA] (2026-10-31) Deja esta columna al primer nivel MAS GRUESO que tenga datos.
     *
     * <p>No basta con `n + 1`: los mips se construyen por celda y el padre puede no existir
     * todavia, asi que se sube hasta encontrar uno que si. Si no hay ninguno, es una huerfana y se
     * publica. (o_-)</p>
     */
    /**
     * [DELTA] (2026-10-31) Deja esta columna al primer nivel MAS GRUESO que tenga datos.
     *
     * <p>No basta con `n + 1`: los mips se construyen por celda y el padre puede no existir
     * todavia, asi que se sube hasta encontrar uno que si. Si no hay ninguno, es una huerfana y se
     * publica. (o_-)</p>
     */
    private static void subir(Almacen almacen, long k, int n, Minecraft mc,
                              double camX, double camZ, int vistaBloques,
                              List<Candid>[] colas, int[] secuencia) {
        int sx = LodSeccion.sxDeClave(k);
        int sz = LodSeccion.szDeClave(k);
        int minY = mc.level.getMinBuildHeight();
        int maxY = mc.level.getMaxBuildHeight() - 1;

        int m = n + 1;
        int px = sx >> 1;
        int pz = sz >> 1;

        while (m <= NIVEL_MAX) {
            if (almacen.hayColumna(m, px, pz,
                    LodSeccion.seccionDe(minY, m), LodSeccion.seccionDe(maxY, m))) {
                break;
            }

            m++;
            px = sx >> (m - n);
            pz = sz >> (m - n);
        }

        if (m > NIVEL_MAX) {
            huerfanas++;
            return;
        }

        // El padre es mas grueso y puede caer ENTERO dentro de los chunks. (x_x)
        if (tapadaPorChunks(mc, px, pz, ladoChunks(m), camX, camZ)) {
            return;
        }

        long clave = LodSeccion.clave(m, px, 0, pz);

        // [DELTA] (2026-10-31) La cobertura del padre (el mismo terreno que sus hijos, pero en un
        // solo nodo): sin ella el padre entraria en la cola sin prioridad. (o_O)
        COBERTURA.putIfAbsent(clave, coberturaDe(almacen, m, px, pz, minY, maxY));

        // [DELTA] (2026-10-31) El padre va a la cola de SU nivel (el mas grueso), que es la que
        // paga su presupuesto: asi el fondo no se come la arena de la costura. (o_O)
        colas[Math.min(m, 2)].add(new Candid(clave, prioridad(clave), secuencia[0]++));
    }

    /**
     * [DELTA] (2026-10-31, D1) DEJA UN CORTE DE QUADTREE: un nodo dibujado no puede tener ni
     * ancestro ni descendiente dibujado.
     *
     * <p>Sin esto, el respaldo hace que dos columnas vecinas acaben en niveles distintos y la malla
     * del padre CUBRA el area del hijo: la misma cara dos veces, z-fighting, y el doble de vertices
     * para el mismo pixel. Con esto, el area que necesita un padre se dibuja ENTERA a ese nivel. Se
     * pierde detalle en una franja de un nodo de ancho; se gana que no haya ni hueco ni doble
     * geometria. (o_O)</p>
     *
     * <p>Es `package-private` y recibe el nivel maximo a proposito: asi la regla se puede probar sin
     * Minecraft ni configuracion (`LodCorteTest`), que es donde vive el riesgo de esta clase. (o_-)</p>
     */
    static List<Long> cortar(Set<Long> elegidas, int nivelMax) {
        // 1. El MAS GRUESO GANA: si un ancestro ya se dibuja, este nodo sobra.
        List<Long> sobran = new ArrayList<>();

        // [DELTA] (2026-10-31) EL FINO GANA (si esta ENTERO cubierto). Antes ganaba el GRUESO
        // siempre, y eso se comia el nivel 0 de la costura: MEDIDO 31-10, `n0Ok=65` columnas con
        // datos a nivel 0 y solo 8 dibujadas a nivel 0 (el resto las tapaba su padre de nivel 1).
        // LA REFERENCIA (Distant Horizons): el nivel es una propiedad del NODO, no de la columna, y
        // el nodo mas fino es el que se dibuja cuando hay datos para el.
        //
        // OJO: si el nodo grueso NO esta entero cubierto por los finos, el grueso se queda (su area
        // la cubren los finos a medias) y los finos de debajo se van (paso 2). Asi no hay ni hueco
        // ni doble geometria: el que gana es el que cubre ENTERO. (o_O)
        for (long k : elegidas) {
            int lvl = LodSeccion.nivelDeClave(k);

            if (lvl == 0) {
                continue;
            }

            int sx = LodSeccion.sxDeClave(k);
            int sz = LodSeccion.szDeClave(k);

            for (int g = lvl - 1; g >= 0; g--) {
                int dif = lvl - g;
                int lado = 1 << dif;
                boolean completo = true;

                for (int dx = 0; dx < lado && completo; dx++) {
                    for (int dz = 0; dz < lado; dz++) {
                        long hijo = LodSeccion.clave(g, (sx << dif) + dx, 0, (sz << dif) + dz);

                        if (!elegidas.contains(hijo)) {
                            completo = false;
                            break;
                        }
                    }
                }

                if (completo) {
                    sobran.add(k);   // el grueso esta ENTERO cubierto por los finos: sobra (x_x)
                }

                // Un nivel basta: si los hijos directos no lo cubren entero, los nietos tampoco.
                break;
            }
        }

        for (long k : sobran) {
            if (LodSeccion.nivelDeClave(k) == 0) {
                n0Corte++;
            }
            elegidas.remove(k);
        }

        // 2. Y el padre tapa a sus hijos: 2^(lvl-f) columnas por lado en el nivel f.
        List<Long> dentro = new ArrayList<>();

        for (long k : elegidas) {
            int lvl = LodSeccion.nivelDeClave(k);

            if (lvl == 0) {
                continue;
            }

            int sx = LodSeccion.sxDeClave(k);
            int sz = LodSeccion.szDeClave(k);

            for (int f = 0; f < lvl; f++) {
                int dif = lvl - f;
                int lado = 1 << dif;

                for (int dx = 0; dx < lado; dx++) {
                    for (int dz = 0; dz < lado; dz++) {
                        long hijo = LodSeccion.clave(f, (sx << dif) + dx, 0, (sz << dif) + dz);

                        if (elegidas.contains(hijo)) {
                            dentro.add(hijo);
                        }
                    }
                }
            }
        }

        for (long k : dentro) {
            if (LodSeccion.nivelDeClave(k) == 0) {
                n0Corte++;
            }
            elegidas.remove(k);
        }

        return new ArrayList<>(elegidas);
    }

    /** Dibuja UNA columna de un nivel: retiene su caja, malla y sube. Ver {@link #construir}. (o_-) */
    private static void dibujarColumna(int nivel, int sx, int sz, List<Pieza> piezas,
                                       Almacen almacen, Minecraft mc, double camX, double camZ) {
        // La franja de altura del mundo, en secciones de ESTE nivel. (o_-)
        int syMin = LodSeccion.seccionDe(mc.level.getMinBuildHeight(), nivel);
        int syMax = LodSeccion.seccionDe(mc.level.getMaxBuildHeight() - 1, nivel);

        long claveColumna = LodSeccion.clave(nivel, sx, 0, sz);

        // Se RETIENEN las de la caja 3x3x3 alrededor de la columna: las de la propia columna
        // para dibujar y las vecinas solo para culear los costados. (⌒‿⌒)
        List<LodSeccion> caja = almacen.retenerListas(nivel,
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
                return;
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
                contar(nivel, vieja.baseX(), vieja.baseZ(), camX, camZ);
                return;
            }

            if (vieja != null) {
                net.vulkanmod.api.CalderaBridge.freeMesh(vieja.handle());
                CACHE.remove(claveColumna);
            }

            LodMalla.Malla malla = MallaAlmacen.construir(columna, caja, MAX_POR_COLUMNA);

            if (malla == null || malla.nVertices() <= 0) {
                noCaben++;
                return;
            }

            int handle = net.vulkanmod.api.CalderaBridge.uploadMesh(
                    malla.vertices(), malla.nVertices(),
                    malla.indices(), malla.nIndices(), true);

            if (handle == 0) {
                noCaben++;
                return;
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
                LOGGER.info("[lod] malla nivel={} base=({},{}) verts={} localX={}..{} localZ={}..{}"
                                + " Y={}..{} => mundoX={}..{} mundoZ={}..{}",
                        nivel, (int) baseX, (int) baseZ, malla.nVertices(),
                        (int) x0, (int) x1, (int) z0, (int) z1, (int) y0, (int) y1,
                        (int) (baseX + x0), (int) (baseX + x1),
                        (int) (baseZ + z0), (int) (baseZ + z1));
            }

            CACHE.put(claveColumna, new Entrada(handle, malla.nVertices(), firma,
                    baseX, baseZ, columna.size()));
            piezas.add(new Pieza(handle, baseX, baseZ, columna.size(), malla.nVertices()));
            acumulado += malla.nVertices();
            dadas++;

            // [DELTA] (2026-10-31, D1) LA EXTENSION REAL, con el CENTRO de ESTA columna: una de
            // nivel 0 mide 32 bloques (+16 al centro) y una de nivel 2 mide 128 (+64). Es lo que ata
            // la niebla a la geometria que existe; con un desplazamiento fijo el anillo de fondo se
            // quedaba corto y el muro de niebla cerraba antes de donde acaba el terreno. (x_x)
            contar(nivel, baseX, baseZ, camX, camZ);
        } finally {
            // SOLTAR SIEMPRE: el desalojo no tira una seccion con refs > 0, y no soltarla es
            // dejarla clavada en el almacen para siempre. (x_x)
            for (LodSeccion s : caja) {
                s.soltar();
            }
        }
    }
    /**
     * [DELTA] (2026-10-31, D1) Contabilidad de lo DIBUJADO, por nivel y por distancia.
     *
     * <p>Se llama en los DOS caminos (malla nueva y handle reusado): si solo contara el camino
     * nuevo, con el terreno quieto (que es el caso normal) el reparto saldria a cero y la sonda
     * mentiria justo cuando todo funciona. (x_x)</p>
     */
    private static void contar(int nivel, double baseX, double baseZ, double camX, double camZ) {
        int medio = ladoBloques(nivel) / 2;
        int dist = (int) Math.hypot(baseX + medio - camX, baseZ + medio - camZ);

        porNivel[Math.min(nivel, 2)]++;

        if (dist > extensionReal) {
            extensionReal = dist;
        }

        masCerca = Math.min(masCerca, dist);
        masLejos = Math.max(masLejos, dist);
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
                "almacen=%s nivel<=%d radio=%d columnas=%d reusadas=%d"
                        + " tapadas=%d sinDatos=%d huerfanas=%d saltadas=%d verts=%d ms=%d"
                        + " porNivel=%d/%d/%d cerca=%d lejos=%d sinCubrir=%d"
                        + " n0Ok=%d n0Sube=%d n0Plan=%d n0Corte=%d n0Presup=%d frontera=%d"
                        + " focal=%.0f cobertura=%.0f",
                ON ? "on" : "off", NIVEL_MAX, RADIO, columnas, reusadas, tapadas,
                sinDatos, huerfanas, saltadas, vertices, ms,
                porNivel[0], porNivel[1], porNivel[2],
                masCerca == Integer.MAX_VALUE ? -1 : masCerca, masLejos, sinCubrir,
                n0Ok, n0Sube, n0Plan, n0Corte, n0Presup, (int) Math.round(frontera),
                focalX, coberturaMedia)
                + " " + histograma();
    }

    /**
     * Extension real del anillo, en bloques.
     *
     * <p>[DELTA] (2026-10-31, D1) YA NO ES EL TEORICO (`radio x lado`): con bandas por nivel el
     * radio teorico del nivel 2 son 1.024 bloques, pero el presupuesto corta mucho antes y la
     * niebla se ataba a un numero que no existia en pantalla (banda estirada = niebla diluida).
     * Ahora es la distancia de la columna MAS LEJANA que se dibujo en la ultima pasada. (x_x)</p>
     */
    public static int extensionBloques() {
        return extensionReal > 0 ? extensionReal : RADIO * ladoBloques(NIVEL_MAX);
    }

    /** Vertices de la ultima reconstruccion (para el resumen del renderer). (o_-) */
    public static int ultimosVertices() {
        return vertices;
    }
}
