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
// sin subir de NIVEL no cabe: para eso estan los mips (cada nivel dobla el lado del nodo y divide
// por 8 la memoria por volumen de mundo). Desde el 31-10 hay hasta el nivel 4 (nodos de 512
// bloques) y la aritmetica de los niveles vive en `NivelesLod`, no aqui. (o_-)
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
import net.minecraft.world.level.ChunkPos;

// [DELTA] (2026-11-14) LAS ESTRUCTURAS CALIENTES DEL PLAN, SIN BOXEO. `cargados` se consulta por
// nodo visitado (64 `hasChunk` a nivel 2) y `COBERTURA` por nodo planificado: con HashMap cada
// casilla es un `Long` y un objeto mas por pasada. Con fastutil (que ya esta en el classpath por
// vanilla) no hay un solo objeto.
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;

import team.visceral.organellium.worldgen.almacen.Almacen;
import team.visceral.organellium.worldgen.almacen.Deposito;
import team.visceral.organellium.worldgen.almacen.PedidoLod;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.MallaAlmacen;
import team.visceral.organellium.worldgen.lod.NivelesLod;
import team.visceral.organellium.worldgen.lod.PaseadorCeldas;
import team.visceral.organellium.worldgen.gpu.Malla;
import team.visceral.organellium.worldgen.gpu.Arena;

/**
 * Convierte secciones del almacen en mallas subidas a la arena. Ver la cabecera del fichero.
 */
public final class FuenteAlmacen {

    /**
     * [DELTA] (2026-10-31) EL INTERRUPTOR DEL MENU (Worldgen -&gt; LOD experimental), con la property
     * por encima. Ver {@link LodSwitch}: el maestro enciende lo que DIBUJA (el anillo desde el
     * almacen), no el camino de alturas. (o_-)
     */
    public static final boolean ON = LodSwitch.almacen();

    /**
     * [DELTA] (2026-10-31, D1) EL NIVEL MAS GRUESO QUE SE DIBUJA.
     *
     * <p>`organellium.lod.almacen.nivel` es el NIVEL MAXIMO: con 1 se dibuja 0 y 1; con 0, solo el
     * 0; con 4, hasta nodos de 512 bloques (16 bloques por voxel). El tope real lo pone
     * {@link NivelesLod#MAX}, no este fichero. (o_-)</p>
     *
     * <p>OJO: los niveles 3 y 4 solo tienen datos si la CADENA DE MIPS los construye
     * (`-Dorganellium.almacen.nivel.max`); sin eso el arbol sube al padre y no se ve nada nuevo.
     * Los dos numeros tienen que ir juntos. (x_x)</p>
     */
    private static final int NIVEL_MAX =
            Math.max(0, Math.min(NivelesLod.MAX,
                    Integer.getInteger("organellium.lod.almacen.nivel", 2)));

    /**
     * [DELTA] (2026-11-14) EL ALCANCE DEL LOD, EN BLOQUES. 0 = derivado del presupuesto (como antes).
     *
     * <p><b>POR QUE EXISTE.</b> Hasta hoy el radio del anillo lo decidia la ARENA
     * ({@link #radioQuePagaLaArena}): el mundo visible terminaba donde terminaba el presupuesto, y
     * con el un BORDE CUADRADO que no tiene nada que ver con la vista ni con la profundidad. Eso es
     * "un anillo alrededor del jugador". Con este numero, el alcance es una decision de PRODUCTO (o
     * la vista, o donde cierra la niebla) y la arena decide <b>cuanto detalle</b> se compra dentro de
     * el, no <b>hasta donde se ve</b>. (o_O)</p>
     *
     * <p>OJO: el alcance NO puede crecer sin datos. El nivel mas grueso paga el borde, asi que el
     * anillo nuevo necesita los mips de ese nivel (`-Dorganellium.almacen.nivel.max`, default 2). Si
     * no estan, el arbol sube al padre y lo que falta se ve como `huerfanas` (nunca como hueco). (x_x)</p>
     */
    private static final int ALCANCE =
            Math.max(0, Integer.getInteger("organellium.lod.alcance", 0));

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
    // [DELTA] (2026-10-31) 48, era 24: la banda fina (el nivel 0, 1 bloque por voxel) es ahora
    // la que el General ve en la costura, y con 24 celdas (24 x 1024 = 24.576 bloques^2) no
    // llegaba a cubrirla. Con la paleta una celda de nivel 0 mide ~2 MB: 48 son ~96 MB de los 512
    // del presupuesto del almacen. (o_-)
    private static final int MAX_PEDIDAS =
            Math.max(1, Integer.getInteger("organellium.lod.almacen.pedidas", 48));

    /** Cada cuantos FRAMES se recoge terreno nuevo, como mucho. 100 ~ 1,7 s a 60 fps. (o_-) */
    private static final int CADA = Math.max(1, Integer.getInteger("organellium.lod.almacen.cada", 100));

    /** Tope de vertices por columna: una columna normal no llega ni a la mitad. (o_-) */
    private static final int MAX_POR_COLUMNA = Integer.getInteger("organellium.lod.almacen.max", 60_000);

    /** Tope TOTAL de vertices: la mitad de la arena, que el resto es del LOD externo. (o_-) */
    /**
     * [DELTA] (2026-10-31) EL TOPE TOTAL DE VERTICES: la arena del LOD.
     *
     * <p>Antes era LA MITAD de la arena ("la otra mitad es del LOD externo"). Con el LOD leyendo
     * del almacen, el LOD externo (el de las alturas) no se dibuja, asi que la arena es toda
     * nuestra. Se deja un 10 % de colchon porque el coste por columna es una estimacion y el
     * bucle de dibujo tiene su propio tope (el real). (o_-)</p>
     */
    private static final int PRESUPUESTO = (int) (Arena.VERTICES * 9L / 10L);

    /**
     * [DELTA] (2026-10-31) EL REPARTO DE LA ARENA ENTRE NIVELES.
     *
     * <p>[DELTA] (2026-10-31) SE MUDO A {@link NivelesLod#repartir}: el reparto y el coste tipico
     * son aritmetica pura de los niveles, y tenerlos aqui obligaba a que este fichero supiera
     * cuantos niveles hay (`REPARTO` de tres porcentajes). La regla no cambio: el nivel mas grueso
     * paga el anillo y lo que sobra se reparte entre los finos. (o_-)</p>
     */

    /** Una columna subida: lo mismo que necesita `drawLodCell`. (o_-) */
    /**
     * [DELTA] (2026-10-31) LA COLUMNA SUBIDA, CON SU CLAVE DE NODO.
     *
     * <p>`clave` es `LodSeccion.clave(nivel, sx, 0, sz)`: viaja hasta el puente para que el compute
     * mida su area en pantalla y el arbol la pueda usar en la pasada siguiente (la cobertura
     * MEDIDA). Sin ella el numero de pixeles no se puede atar a ningun nodo. (o_-)</p>
     */
    public record Pieza(int handle, double baseX, double baseZ, int secciones, int vertices, long clave) {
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
    /** [DELTA] (2026-10-31) Raices con datos que NO CABEN en la arena (agujero de verdad). (o_-) */
    private static int sinPresup;

    /** [DELTA] (2026-10-31) El radio del anillo que salio del presupuesto (para la sonda). (o_-) */
    private static int radioPlan;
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

    /** [DELTA] (2026-10-31) Nodos cubiertos A MEDIAS por los chunks (los que se refinan). (o_-) */
    private static int parciales;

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
    private static final Long2DoubleOpenHashMap COBERTURA = new Long2DoubleOpenHashMap();

    /**
     * [DELTA] (2026-11-14) LAS COLUMNAS QUE ESTA PASADA DIBUJO. Antes el "que se fue del anillo" se
     * calculaba con un bucle O(n^2) (`for (Pieza p : piezas)` dentro del bucle de la cache): con
     * ~200 columnas son 40.000 comparaciones por pasada para averiguar algo que se sabe al dibujar.
     * Ahora se apunta la clave al dibujarla y lo que no esta en el conjunto se suelta. (o_-)
     */
    private static final it.unimi.dsi.fastutil.longs.LongOpenHashSet VIVAS =
            new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

    /**
     * [DELTA] (2026-10-31) LA COBERTURA MEDIDA EN LA GPU, por clave de nodo (el lado mayor de su
     * caja proyectada, en PIXELES).
     *
     * <p><b>POR QUE ESTO Y NO LA FORMULA.</b> `coberturaDe` estima con `focal x focal / d^2` y un
     * `cos` a mano; la GPU mide lo que la caja ocupa EN PANTALLA con la matriz del frame. La
     * diferencia se nota justo donde importa: celdas de canto, cerca del borde del frustum y
     * esquinas (que la formula inflaba o desinflaba). Y no es un detalle de precision: el NIVEL del
     * arbol sale de aqui, o sea que se decide con el area real. (o_O)</p>
     *
     * <p>La escribe `LodRenderer` cada vez que reconstruye, con lo que el compute midio en el frame
     * anterior (un frame de latencia: el terreno no se mueve). 0 = sin medida (fuera de vista), y
     * entonces el arbol cae a la formula geometrica. (o_-)
     */
    private static volatile Map<Long, Double> COBERTURA_MEDIDA = Map.of();

    /** [DELTA] (2026-10-31) Nodos del plan que SI tenian medida (para la sonda). (o_-) */
    private static int cobMedidas;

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
        return ArbolLod.nivelIdeal(pixelesPorBloque, NIVEL_MAX);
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
    private static final int[] porNivel = new int[NIVEL_MAX + 1];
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
     * [DELTA] (2026-10-31) RECIBE LA COBERTURA MEDIDA EN LA GPU (la llama `LodRenderer` antes de
     * planificar).
     *
     * <p>`claves[i]` es el nodo y `areas[2i]`/`areas[2i+1]` su caja proyectada (ancho y alto en
     * pixeles). Se guarda el MAYOR de los dos: es el lado del nodo en pantalla, que es lo que hay
     * que comparar con el tamano de un voxel para decidir el nivel. Las celdas sin medida (0) no se
     * guardan: `coberturaPx` devuelve 0 y el arbol usa la formula geometrica. (o_-)</p>
     */
    public static void recibirCobertura(long[] claves, float[] areas, int n) {
        if (claves == null || areas == null || n <= 0) {
            COBERTURA_MEDIDA = Map.of();
            return;
        }

        int k = Math.min(n, Math.min(claves.length, areas.length / 2));
        Map<Long, Double> medidas = new HashMap<>(Math.max(16, k * 2));

        for (int i = 0; i < k; i++) {
            float ancho = areas[i * 2];
            float alto = areas[i * 2 + 1];

            if (ancho <= 0.0f && alto <= 0.0f) {
                continue;   // fuera de vista: sin medida (o_-)
            }

            medidas.put(claves[i], (double) Math.max(ancho, alto));
        }

        COBERTURA_MEDIDA = medidas;
    }

    /** [DELTA] (2026-10-31) La cobertura medida de un nodo (px), o 0 si no hay medida. (o_-) */
    private static double coberturaMedidaDe(long clave) {
        Double d = COBERTURA_MEDIDA.get(clave);

        return d == null ? 0.0 : d;
    }

    /** [DELTA] (2026-10-31) Cuantos nodos traen medida (para la sonda). (o_-) */
    public static int nodosMedidos() {
        return COBERTURA_MEDIDA.size();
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
     * Chunks por lado de una seccion del nivel pedido: 0 =&gt; 2, 1 =&gt; 4, 4 =&gt; 32.
     *
     * <p>[DELTA] (2026-10-31) DELEGA EN {@link NivelesLod}: la trampa del desplazamiento (que sigue
     * documentada alli, `4 << (NIVEL - 1)` desborda con nivel 0) y el numero viven en un solo
     * sitio. Tener aqui una copia era tener DOS formas de equivocarse con el mismo nivel. (x_x)</p>
     */
    private static int ladoChunks(int nivel) {
        return NivelesLod.ladoChunks(nivel);
    }

    /** Bloques por lado de una seccion del nivel pedido: nivel 1 =&gt; 64, nivel 4 =&gt; 512. (o_-) */
    private static int ladoBloques(int nivel) {
        return NivelesLod.ladoBloques(nivel);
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
        parciales = 0;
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

        for (int n = 0; n < porNivel.length; n++) {
            porNivel[n] = 0;
        }

        masCerca = Integer.MAX_VALUE;
        masLejos = 0;

        // El pedido de nivel 0 es UNO para toda la pasada (el deposito conserva las celdas que el
        // LOD dibuja a 1 bloque por voxel). (o_-)
        Set<Long> pedidas = new HashSet<>();
        // [DELTA] (2026-11-14) las columnas de ESTA pasada (ver `VIVAS`). (o_-)
        VIVAS.clear();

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
        // [DELTA] (2026-11-14) Se mira el conjunto de las dibujadas (`VIVAS`), no un bucle O(n^2)
        // sobre las piezas: el resultado es el mismo y el coste pasa de n^2 a n. (o_-)
        int fuera = 0;
        Iterator<Map.Entry<Long, Entrada>> it = CACHE.entrySet().iterator();

        while (it.hasNext()) {
            Map.Entry<Long, Entrada> e = it.next();

            if (!VIVAS.contains(e.getKey())) {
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
     * [DELTA] (2026-11-14) EL RADIO DEL ANILLO QUE LA ARENA PUEDE PAGAR (el camino sin alcance fijo).
     *
     * <p>El anillo del LOD son las columnas del nivel mas grueso. Lo que lo paga es el
     * presupuesto del nivel GRUESO (`tope[nivelMax]`), no el total: el anillo entero se dibuja al
     * nivel mas grueso (que es barato) y el dinero que sobra se gasta en el detalle fino de la
     * costura.</p>
     *
     * <p>MEDIDO 31-10: con el anillo entero (radio 8 del nivel mas grueso = 17x17 = 289 columnas)
     * a 5.000 vertices cada una, el anillo costaba 1.445.000 vertices y la arena del LOD eran
     * 349.050: <b>se pagaba el 413 %</b>. O sea: el 75 % del anillo se quedaba SIN DIBUJAR (los
     * agujeros de la captura) y lo que si cabia eran mesetas sueltas: de ahi el aspecto de
     * "buggeado". (x_x)</p>
     *
     * <p>[DELTA] (2026-11-14) ESTE ES EL CAMINO VIEJO, y es el que define "un anillo alrededor del
     * jugador": el alcance sale de la arena. Se conserva como respaldo y para el A/B; el camino
     * nuevo es `-Dorganellium.lod.alcance=N` ({@link #radioDelAlcance}). (o_-)</p>
     */
    private static int radioQuePagaLaArena(long topeGrueso) {
        return NivelesLod.radioQuePaga(topeGrueso, NIVEL_MAX);
    }

    /**
     * [DELTA] (2026-10-31) EL COSTE TIPICO DE UN NODO (una columna), en vertices.
     *
     * <p>[DELTA] (2026-10-31) SE MUDO A {@link NivelesLod#costeTipico}: la tabla es la misma para
     * el arbol, el reparto y el anillo, y tenerla aqui obligaba a que el 3 fuera un caso aparte.
     * OJO: esto es la ESTIMACION (la primera vez que se ve una celda); en cuanto la columna se
     * malla, manda el coste MEDIDO del cache (`coste`). (o_-)</p>
     */
    private static int costeNodo(int nivel) {
        return NivelesLod.costeTipico(nivel);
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
        int centroSx = LodSeccion.seccionDe(Mth.floor(camX), 0);
        int centroSz = LodSeccion.seccionDe(Mth.floor(camZ), 0);

        // [DELTA] (2026-11-14) MEMO: medir la frontera cuesta un anillo de celdas x `hasChunk` por
        // celda (441 celdas a vista 12, 4 chunks cada una) y el resultado solo cambia cuando el
        // jugador CRUZA DE SECCION (32 bloques) o cuando cambia la vista. Sin memo, cada pasada
        // pagaba ~1.800 `hasChunk` para obtener el mismo numero. (o_-)
        if (centroSx == fronteraSx && centroSz == fronteraSz && vistaBloques == fronteraVista
                && fronteraValor > 0.0) {
            return fronteraValor;
        }

        int lado = ladoBloques(0);
        int nc = ladoChunks(0);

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

        fronteraSx = centroSx;
        fronteraSz = centroSz;
        fronteraVista = vistaBloques;
        fronteraValor = mejor == Double.MAX_VALUE ? vistaBloques : mejor;

        return fronteraValor;
    }

    /** [DELTA] (2026-11-14) Memo de `medirFrontera` (ver alli). (o_-) */
    private static int fronteraSx = Integer.MIN_VALUE;
    private static int fronteraSz = Integer.MIN_VALUE;
    private static int fronteraVista = -1;
    private static double fronteraValor;

    /**
     * [DELTA] (2026-10-31) EL ARBOL DEL LOD: UN NODO SE DIBUJA ENTERO O SE SUBDIVIDE EN SUS 4 HIJOS.
     *
     * <p><b>LO QUE ESTA CLASE APORTA AL ARBOL.</b> El arbol ({@link ArbolLod}) es puro y decide; aqui
     * solo se le dan las cuatro consultas que dependen de Minecraft (el almacen, los chunks reales,
     * la distancia y el coste), el focal del frame y el reparto de la arena.</p>
     *
     * <p><b>LA REGLA (la de Voxy y Distant Horizons).</b> Un nodo del arbol (un cuadtree de
     * columnas: nivel 0 = 32 bloques de lado, y el doble en cada nivel hasta el 4) se dibuja
     * <b>ENTERO</b> o se subdivide en sus <b>4 HIJOS</b> (2x2 en XZ; en Y el nodo ya lleva su
     * columna entera). Nunca se mezcla: un padre y su hijo no se dibujan a la vez. Por eso la
     * transicion entre niveles cae en el BORDE de un nodo (una frontera limpia) y no en un mosaico
     * de columnas a distinto nivel.</p>
     *
     * <p><b>HISTORIA (para no volver):</b> antes esto era un bucle por BANDAS de distancia que
     * dibujaba y decidia a la vez. Con bandas disjuntas, un nivel sin datos dejaba un AGUJERO en vez
     * de un respaldo (MEDIDO 31-10 con `banda0=64`: `sinDatos=283` y cielo en medio del terreno) y
     * elegir el nivel por distancia ponia dos columnas vecinas en niveles distintos
     * (`porNivel=11/29/11`, un mosaico). Las dos cosas las arregla el arbol: el nivel lo decide el
     * AREA EN PANTALLA y el nodo es entero o nada. (x_x)</p>
     *
     * <p><b>EL ORDEN: DE CERCA A LEJOS.</b> El presupuesto se gasta en lo que mas se ve: las
     * raices (los nodos mas gruesos) se recorren de cerca a lejos, y dentro de cada raiz los cuatro
     * hijos tambien de cerca a lejos. Un nodo que no cabe en el presupuesto NO se dibuja a medias:
     * se devuelve el fallo y lo dibuja el PADRE (mas tosco, pero barato y sin hueco).</p>
     *
     * <p><b>EL DATO DE LA PANTALLA.</b> El nivel que pide la pantalla es el de la densidad de
     * pixeles (ver `nivelPorDensidad`): un voxel tiene que medir al menos un pixel. Si el nodo es
     * MAS GRUESO de lo que pide la pantalla, se subdivide; si es mas fino, se dibuja entero (se
     * desperdicia un poco de arena, pero el detalle se ve).</p>
     */
    private static List<Long> planificar(Almacen almacen, Minecraft mc, double camX, double camZ,
                                         int vistaBloques, Set<Long> pedidas) {
        COBERTURA.clear();

        int minY = mc.level.getMinBuildHeight();
        int maxY = mc.level.getMaxBuildHeight() - 1;

        // [DELTA] (2026-10-31) LA FRONTERA, MEDIDA: el alcance del LOD empieza donde acaban los
        // chunks de verdad, no en la vista del cliente. (o_O)
        frontera = medirFrontera(mc, camX, camZ, vistaBloques);

        // [DELTA] (2026-10-31) LA PROYECCION: el focal (pixeles por bloque) y el ojo. (o_O)
        medirProyeccion(mc);

        // [DELTA] (2026-10-31) EL REPARTO DE LA ARENA ENTRE NIVELES (cuanto puede gastar cada
        // nivel) y, con el, el RADIO del anillo.
        // OJO: el anillo se paga con la casilla del NIVEL MAS GRUESO (`tope[NIVEL_MAX]`), no con la
        // 2. Con `tope[2]` escrito a mano y el default (`nivel=1`) el reparto devuelve DOS casillas
        // y esto reventaba con ArrayIndexOutOfBounds en la primera pasada. (x_x)
        long[] tope = repartirPresupuesto();
        // [DELTA] (2026-11-14) EL RADIO: CON `alcance` ES UNA DECISION DE PRODUCTO; SIN EL, EL CAMINO DE
        // SIEMPRE (el radio que paga el presupuesto). El default NO cambia de comportamiento: asi el
        // A/B contra "lo de antes" es el mismo binario con dos valores de la perilla. (o_O)
        int radioNivel = ALCANCE > 0
                ? NivelesLod.radioAnillo(PRESUPUESTO, NIVEL_MAX, radioDelAlcance())
                : radioQuePagaLaArena(tope[NIVEL_MAX]);
        radioPlan = radioNivel;

        int centroSx = LodSeccion.seccionDe(Mth.floor(camX), 0);
        int centroSz = LodSeccion.seccionDe(Mth.floor(camZ), 0);

        // [DELTA] (2026-10-31) LAS RAICES: los nodos mas gruesos que cubren el anillo, en celdas
        // de nivel 0. (o_O)
        int radioCeldas = radioNivel * (1 << NIVEL_MAX);
        int rx0 = (centroSx - radioCeldas) >> NIVEL_MAX;
        int rz0 = (centroSz - radioCeldas) >> NIVEL_MAX;
        int rx1 = (centroSx + radioCeldas) >> NIVEL_MAX;
        int rz1 = (centroSz + radioCeldas) >> NIVEL_MAX;

        int nRaices = (rx1 - rx0 + 1) * (rz1 - rz0 + 1);
        int[] rx = new int[nRaices];
        int[] rz = new int[nRaices];
        int k = 0;

        for (int x = rx0; x <= rx1; x++) {
            for (int z = rz0; z <= rz1; z++) {
                rx[k] = x;
                rz[k] = z;
                k++;
            }
        }

        // [DELTA] (2026-10-31) EL ARBOL (la clase `ArbolLod`, que es pura y se prueba entera:
        // `LodArbolTest`). La regla: un nodo se dibuja ENTERO o se subdivide en sus 4 hijos; si un
        // hijo falla, dibuja el padre. (o_O)
        Consulta consulta = new Consulta(almacen, mc, camX, camZ, minY, maxY);

        ArbolLod.Plan plan = ArbolLod.planificar(consulta, focalX, NIVEL_MAX, rx, rz, tope,
                (bx, bz) -> {
                    if (pedidas.size() < MAX_PEDIDAS) {
                        pedidas.add(PedidoLod.claveDeBloque(bx, bz));
                    }
                });

        // [DELTA] (2026-10-31) LA COBERTURA (la usa la sonda) y el HISTOGRAMA por distancia (el
        // instrumento que destapo el hueco de la costura, landmine 56). (o_O)
        double suma = 0;
        int n = 0;
        cobMedidas = 0;

        for (long clave : plan.nodos) {
            int lvl = LodSeccion.nivelDeClave(clave);
            int sx = LodSeccion.sxDeClave(clave);
            int sz = LodSeccion.szDeClave(clave);

            // [DELTA] (2026-10-31) La MEDIDA manda: si la GPU midio este nodo, la sonda publica su
            // area real en pantalla; si no, la estimacion de siempre. (o_-)
            double medida = coberturaMedidaDe(clave);

            if (medida > 0.0) {
                cobMedidas++;
                COBERTURA.put(clave, medida * medida);
            } else {
                COBERTURA.put(clave, coberturaDe(almacen, lvl, sx, sz, minY, maxY));
            }

            suma += COBERTURA.get(clave);
            n++;

            histDibuja[cubo(consulta.distancia(lvl, sx, sz))]++;

            if (lvl == 0) {
                n0Ok++;
                n0Plan++;
            } else {
                n0Sube++;
            }
        }

        coberturaMedia = n == 0 ? 0 : suma / n;

        // [DELTA] (2026-10-31) LAS RAICES QUE NO SE PUDIERON RESOLVER (el hueco de verdad: no hay
        // datos o no hay presupuesto). (o_-)
        for (int[] hueco : plan.huecos) {
            double d = consulta.distancia(NIVEL_MAX, hueco[0], hueco[1]);
            histHuerfana[cubo(d)]++;
            histVacia[cubo(d)]++;
            huerfanas++;
        }

        sinPresup = 0;

        return plan.nodos;
    }

    /**
     * [DELTA] (2026-10-31) LAS CONSULTAS DEL ARBOL: el almacen, los chunks, la distancia y el
     * coste. Son las cuatro cosas que dependen de Minecraft, y por eso el arbol esta en otra clase
     * (que se puede probar sin juego: `LodArbolTest`). (o_-)
     */
    private static final class Consulta implements ArbolLod.Consulta {

        private final Almacen almacen;
        private final Minecraft mc;
        private final double camX;
        private final double camZ;
        private final int minY;
        private final int maxY;

        Consulta(Almacen almacen, Minecraft mc, double camX, double camZ, int minY, int maxY) {
            this.almacen = almacen;
            this.mc = mc;
            this.camX = camX;
            this.camZ = camZ;
            this.minY = minY;
            this.maxY = maxY;
        }

        @Override
        public boolean hayDatos(int nivel, int sx, int sz) {
            return almacen.hayColumna(nivel, sx, sz,
                    LodSeccion.seccionDe(minY, nivel),
                    LodSeccion.seccionDe(maxY, nivel));
        }

        /**
         * [DELTA] (2026-10-31) CHUNKS CARGADOS DEL NODO, CONTADOS UNA VEZ POR PASADA.
         *
         * <p>`tapada` y `parcial` preguntan lo mismo del mismo nodo (y el arbol los llama
         * seguidos), y a nivel 2 eso son 64 `hasChunk` por nodo: contarlo dos veces doblaria el
         * coste del plan por nada. (o_-)</p>
         */
        private final java.util.Map<Long, Integer> cargados = new java.util.HashMap<>();

        /**
         * [DELTA] (2026-11-14) `hasChunk` MEMOIZADO POR CHUNK.
         *
         * <p>El arbol pregunta por el MISMO chunk desde muchos nodos (un chunk cae en decenas de
         * nodos candidatos) y una celda de nivel 2 son 64 chunks. Contando por nodo con `hasChunk`
         * directo, una pasada se iba a decenas de miles de consultas al `ChunkMap`; con este memo es
         * una por chunk de la zona. Es el mismo dato, preguntado una vez. (o_-)</p>
         */
        private final Long2ByteOpenHashMap cargadoChunk = new Long2ByteOpenHashMap();

        private int cargados(int nivel, int sx, int sz) {
            long k = LodSeccion.clave(nivel, sx, 0, sz);
            Integer v = cargados.get(k);

            if (v == null) {
                v = contarCargados(sx, sz, ladoChunks(nivel));
                cargados.put(k, v);
            }

            return v;
        }

        /** [DELTA] (2026-11-14) Cuenta los chunks cargados de la celda, por el memo. (o_-) */
        private int contarCargados(int sx, int sz, int nc) {
            int cx0 = sx * nc;
            int cz0 = sz * nc;
            int n = 0;

            for (int i = 0; i < nc; i++) {
                for (int j = 0; j < nc; j++) {
                    if (chunkCargado(cx0 + i, cz0 + j)) {
                        n++;
                    }
                }
            }

            return n;
        }

        /** [DELTA] (2026-11-14) ¿Este chunk esta cargado? (memoizado; -1 = no preguntado) (o_-) */
        private boolean chunkCargado(int cx, int cz) {
            long k = ChunkPos.asLong(cx, cz);
            byte v = cargadoChunk.get(k);

            if (v != 0) {
                return v > 0;
            }

            boolean hay = mc.level != null && mc.level.getChunkSource().hasChunk(cx, cz);
            cargadoChunk.put(k, (byte) (hay ? 1 : -1));

            return hay;
        }

        /**
         * [DELTA] (2026-10-31) SOLO CUENTA COMO TAPADA LA CELDA ENTERA.
         *
         * <p>Antes una celda A MEDIAS se resolvia con el chunk que mira a la camara, y con celdas de
         * 128 bloques eso dejaba hasta 128 bloques sin que los dibujara nadie (el corte que reporto
         * el General: "como si entre medio tuvieran chunks invisibles"). Ahora la parcial NO se
         * resuelve aqui: se refina en el arbol (`parcial`) hasta el nivel 0. (x_x)</p>
         */
        @Override
        public boolean tapada(int nivel, int sx, int sz) {
            int nc = ladoChunks(nivel);
            boolean t = cargados(nivel, sx, sz) == nc * nc;

            if (t) {
                tapadasLocal++;
                histTapada[cubo(distancia(nivel, sx, sz))]++;
            }

            return t;
        }

        /** [DELTA] (2026-10-31) Cubierta a medias: el arbol la refina hasta el nivel 0. (o_O) */
        @Override
        public boolean parcial(int nivel, int sx, int sz) {
            int nc = ladoChunks(nivel);
            int c = cargados(nivel, sx, sz);

            if (c > 0 && c < nc * nc) {
                parciales++;
                return true;
            }

            return false;
        }

        @Override
        public double distancia(int nivel, int sx, int sz) {
            return distanciaNodo(almacen, nivel, sx, sz, minY, maxY);
        }

        @Override
        public int coste(int nivel, int sx, int sz) {
            Entrada cacheada = CACHE.get(LodSeccion.clave(nivel, sx, 0, sz));
            return cacheada != null && cacheada.vertices() > 0
                    ? cacheada.vertices()
                    : costeNodo(nivel);
        }

        /**
         * [DELTA] (2026-10-31) LA COBERTURA MEDIDA EN LA GPU (el lado de la caja proyectada, en
         * pixeles). 0 = sin medida (la celda no estaba en el frustum) y el arbol cae a la formula
         * geometrica. (o_-)
         */
        @Override
        public double coberturaPx(int nivel, int sx, int sz) {
            return coberturaMedidaDe(LodSeccion.clave(nivel, sx, 0, sz));
        }

        /**
         * [DELTA] (2026-11-14) LO QUE OCUPA EN PANTALLA: es lo que ordena el reparto de la arena.
         *
         * <p>Solo usa la medida de la GPU (area de la caja proyectada). Un nodo sin medida (nunca
         * dibujado, o fuera del frustum) devuelve 0 y el arbol cae al orden por distancia, asi que
         * sin GPU el comportamiento es el de antes y `LodArbolTest` no necesita nada nuevo. (o_-)</p>
         */
        @Override
        public double prioridad(int nivel, int sx, int sz) {
            double medido = coberturaMedidaDe(LodSeccion.clave(nivel, sx, 0, sz));

            return medido > 0.0 ? medido * medido : 0.0;
        }
    }

    /**
     * [DELTA] (2026-10-31) EL REPARTO DE LA ARENA ENTRE LOS NIVELES.
     *
     * <p>El nivel de cada nodo lo decide la PANTALLA (la densidad de pixeles). Este metodo decide
     * CUANTO puede gastar cada nivel: son DOS COSAS y hacerlas con el mismo numero hace las dos
     * mal (landmine 59).</p>
     *
     * <p>La regla (el nivel mas grueso paga el anillo y el resto se reparte entre los finos) y su
     * aritmetica viven en {@link NivelesLod#repartir}: aqui solo se le pasa la arena y el nivel
     * mas grueso, para que este fichero no tenga que saber cuantos niveles hay. (o_-)</p>
     */
    private static long[] repartirPresupuesto() {
        return NivelesLod.repartir(PRESUPUESTO, NIVEL_MAX, radioDelAlcance());
    }

    /**
     * [DELTA] (2026-11-14) EL RADIO QUE PIDE EL ALCANCE DE PRODUCTO, en celdas del nivel mas grueso.
     * 0 = no hay alcance fijo (lo decide el presupuesto, como antes). (o_-)
     */
    private static int radioDelAlcance() {
        if (ALCANCE <= 0) {
            return 0;
        }

        int lado = Math.max(1, ladoBloques(NIVEL_MAX));

        return Math.max(1, (ALCANCE + lado - 1) / lado);
    }

    /**
     * [DELTA] (2026-10-31) LA DISTANCIA AL NODO (para el nivel que pide la pantalla y para el
     * orden de cerca a lejos).
     *
     * <p>La altura sale del terreno (el almacen): sin ella, el espectador a 180 de altura mide
     * al suelo desde el ojo y la distancia sale inflada (y con ella, el nivel). (o_O)</p>
     */
    private static double distanciaNodo(Almacen almacen, int n, int sx, int sz,
                                        int minY, int maxY) {
        int syMin = LodSeccion.seccionDe(minY, n);
        int syMax = LodSeccion.seccionDe(maxY, n);
        int altura = alturaTerreno(almacen, n, sx, sz, syMin, syMax);
        double cy = altura > 0 ? altura : (minY + maxY) * 0.5;

        double L = ladoBloques(n);
        double cx = (sx + 0.5) * L;
        double cz = (sz + 0.5) * L;
        double dx = cx - ojoX;
        double dy = cy - ojoY;
        double dz = cz - ojoZ;

        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }


    /**
     * [DELTA] (2026-10-31) DEJA UN CORTE DE QUADTREE: un nodo dibujado no puede tener ni
     * ancestro ni descendiente dibujado.
     *
     * <p>[DELTA] (2026-10-31) <b>YA NO LO USA EL PLAN (el ARBOL lo garantiza por construccion:
     * un padre y su hijo nunca se dibujan a la vez).</b> Se queda el metodo porque el INVARIANTE
     * sigue siendo el que hay que mirar (`LodCorteTest`), y porque si el arbol se cambia otra vez
     * el corte es la red de seguridad. (o_-)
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

            // [DELTA] (2026-10-31) LA MASCARA ENTRA EN LA FIRMA: si un chunk se carga o se va, la malla
            // tiene que remallarse (si no, se reusaria la de antes y el borde quedaria con el hueco o con
            // el solape de la mascara vieja). (x_x)
            int mascara = mascaraDeChunks(mc, nivel, sx, sz);
            long firma = firma(columna, mascara);
            Entrada vieja = CACHE.get(claveColumna);

            // [DELTA] LA MISMA FIRMA => EL MISMO HANDLE. No se remalla ni se resube: es lo que
            // convierte el tiron de 110-237 ms en casi nada cuando el terreno no cambio. (o_-)
            if (vieja != null && vieja.firma() == firma) {
                piezas.add(new Pieza(vieja.handle(), vieja.baseX(), vieja.baseZ(),
                        vieja.secciones(), vieja.vertices(), claveColumna));
                acumulado += vieja.vertices();
                reusadas++;
                dadas++;
                VIVAS.add(claveColumna);
                contar(nivel, vieja.baseX(), vieja.baseZ(), camX, camZ);
                return;
            }

            if (vieja != null) {
                net.vulkanmod.api.CalderaBridge.freeMesh(vieja.handle());
                CACHE.remove(claveColumna);
            }

            Malla malla = MallaAlmacen.construir(columna, caja, MAX_POR_COLUMNA, mascara,
                    nivelMarDe(mc));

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
            piezas.add(new Pieza(handle, baseX, baseZ, columna.size(), malla.nVertices(), claveColumna));
            acumulado += malla.nVertices();
            dadas++;
            VIVAS.add(claveColumna);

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

        porNivel[Math.min(nivel, porNivel.length - 1)]++;

        if (dist > extensionReal) {
            extensionReal = dist;
        }

        masCerca = Math.min(masCerca, dist);
        masLejos = Math.max(masLejos, dist);
    }

    /**
     * [DELTA] (2026-10-31) EL PLANO DEL AGUA, que es el nivel del mar del mundo.
     *
     * <p>Se mide UNA vez por columna (no por quad) y sirve para que la tapa del agua caiga siempre
     * en el mismo plano, sea cual sea el nivel del LOD: sin eso el mip sube la superficie un bloque
     * por nivel y en el borde de dos niveles sale la LINEA. Sin mundo (un test, el servidor) se
     * devuelve `SIN_PIN` y el mesher no toca nada. (o_-)</p>
     */
    private static int nivelMarDe(Minecraft mc) {
        return mc.level == null ? MallaAlmacen.SIN_PIN : mc.level.getSeaLevel();
    }

    /**
     * [DELTA] (2026-10-31) QUE CUADRANTES DE LA CELDA YA DIBUJA EL TERRENO REAL.
     *
     * <p>Solo aplica al nivel 0, que es donde una celda son exactamente 2x2 chunks (32 bloques, 16
     * por chunk): ahi el chunk y el cuadrante coinciden al bloque. En niveles mas gruesos la celda
     * son 4x4 u 8x8 chunks y el arbol ya la refina (`ArbolLod.parcial`), asi que aqui no hay nada
     * que enmascarar. (o_-)</p>
     *
     * <p>Sin esto, el borde se dibujaba DOS veces (el chunk y el LOD) y las dos superficies, que no
     * son identicas, se cruzaban en rayas. MEDIDO 31-10 en la captura: la nieve del borde salia
     * rayada. (x_x)</p>
     */
    private static int mascaraDeChunks(Minecraft mc, int nivel, int sx, int sz) {
        if (nivel != 0 || mc.level == null) {
            return 0;
        }

        int cx0 = sx * ladoChunks(0);
        int cz0 = sz * ladoChunks(0);
        int mascara = 0;

        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 2; j++) {
                if (mc.level.getChunkSource().hasChunk(cx0 + i, cz0 + j)) {
                    mascara |= 1 << (i | (j << 1));
                }
            }
        }

        return mascara;
    }

    /**
     * Firma del contenido de la columna: `clave` y `noAire` de cada seccion. Si cambia, se remalla.
     * No es criptografica: es un detector de "esto se ha vuelto a escribir". (o_-)
     */
    private static long firma(List<LodSeccion> columna, int mascara) {
        long f = 0x9E3779B97F4A7C15L ^ (mascara * 0x100000001B3L);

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
                        + " tapadas=%d sinDatos=%d huerfanas=%d sinPresup=%d saltadas=%d verts=%d ms=%d"
                        + " porNivel=%s cerca=%d lejos=%d sinCubrir=%d"
                        + " n0Ok=%d n0Sube=%d n0Plan=%d n0Presup=%d frontera=%d"
                        + " focal=%.0f cobertura=%.0f cob=%d parcial=%d",
                ON ? "on" : "off", NIVEL_MAX, radioPlan, columnas, reusadas, tapadas,
                sinDatos, huerfanas, sinPresup, saltadas, vertices, ms,
                porNivelTexto(),
                masCerca == Integer.MAX_VALUE ? -1 : masCerca, masLejos, sinCubrir,
                n0Ok, n0Sube, n0Plan, n0Presup, (int) Math.round(frontera),
                focalX, coberturaMedia, cobMedidas, parciales)
                + " " + histograma();
    }

    /**
     * [DELTA] (2026-10-31) EL REPARTO POR NIVEL COMO TEXTO: {@code 9/10/22} con tres niveles,
     * {@code 9/10/22/5/1} con cinco.
     *
     * <p>Antes era `%d/%d/%d` con tres argumentos escritos a mano: con los niveles 3 y 4 la sonda
     * habria publicado TRES numeros para cinco niveles, y dos de ellos mal (los contaba en el
     * indice 2). Una sonda que no dice que corrio es peor que no tener sonda (L9). (x_x)</p>
     */
    private static String porNivelTexto() {
        StringBuilder sb = new StringBuilder(porNivel.length * 4);

        for (int n = 0; n < porNivel.length; n++) {
            if (n > 0) {
                sb.append('/');
            }

            sb.append(porNivel[n]);
        }

        return sb.toString();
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
        // [DELTA] (2026-10-31) El radio sale del presupuesto (ver `radioPlan`), no de un flag:
        // el anillo es el que la arena puede pagar. (o_-)
        return extensionReal > 0 ? extensionReal : radioPlan * ladoBloques(NIVEL_MAX);
    }

    /** Vertices de la ultima reconstruccion (para el resumen del renderer). (o_-) */
    public static int ultimosVertices() {
        return vertices;
    }
}
