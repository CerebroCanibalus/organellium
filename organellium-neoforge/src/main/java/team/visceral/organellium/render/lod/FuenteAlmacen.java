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

    /** [DELTA] (D1) Distancia de la columna mas lejana dibujada en la ultima pasada, en bloques. */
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
     * [DELTA] (2026-10-31, D1) La banda de distancia de cada nivel, en bloques.
     *
     * <p>Nivel 0 desde el borde de los chunks hasta `vista + BANDA0`; nivel 1 hasta `+ BANDA1`;
     * nivel 2 el resto. La banda 0 NO puede crecer mucho: a nivel 0 una celda son 12,58 MB y el
     * presupuesto del almacen es 256 MB, o sea ~20 celdas. (x_x)</p>
     */
    private static float[] banda(int nivel, int vistaBloques) {
        // BANDA0 = 0 => la banda del nivel 0 se queda VACIA y el nivel 1 cubre desde 0 (los chunks
        // filtran lo de dentro con `tapadas`). Asi el defecto es exactamente el dibujo de antes. (o_-)
        float b0 = BANDA0 <= 0 ? 0.0f : vistaBloques + BANDA0;
        float b1 = (BANDA0 <= 0 ? vistaBloques : b0) + BANDA1;

        return switch (nivel) {
            case 0 -> new float[] {0.0f, b0};
            case 1 -> new float[] {b0, b1};
            default -> new float[] {b1, Float.MAX_VALUE};
        };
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
    private static List<Long> planificar(Almacen almacen, Minecraft mc, double camX, double camZ,
                                         int vistaBloques, Set<Long> pedidas) {
        Set<Long> elegidas = new java.util.LinkedHashSet<>();

        int minY = mc.level.getMinBuildHeight();
        int maxY = mc.level.getMaxBuildHeight() - 1;

        for (int nivel = 0; nivel <= NIVEL_MAX; nivel++) {
            float[] b = banda(nivel, vistaBloques);

            if (b[1] <= b[0]) {
                continue;   // banda vacia: no hay nada que dibujar a este nivel (o_-)
            }

            int lado = ladoBloques(nivel);
            int centroSx = LodSeccion.seccionDe(Mth.floor(camX), nivel);
            int centroSz = LodSeccion.seccionDe(Mth.floor(camZ), nivel);

            // Radio que cubre el borde exterior de la banda. La banda del nivel mas grueso no tiene
            // fin (Float.MAX_VALUE), asi que se corta en RADIO: es el anillo que el presupuesto
            // puede pagar, y pedir mas solo gasta iteracion. (o_-)
            int radio = b[1] >= Float.MAX_VALUE / 2
                    ? RADIO
                    : Math.min(RADIO * 2, (int) Math.ceil(b[1] / lado) + 1);

            if (radio < 0) {
                radio = 0;
            }

            int[] anillo = PaseadorCeldas.anillo(centroSx, centroSz, 0, radio);

            for (int i = 0; i < anillo.length; i += 2) {
                int sx = anillo[i];
                int sz = anillo[i + 1];

                // La distancia al CENTRO de la seccion decide a que banda pertenece. (o_-)
                double cx = (sx + 0.5) * lado;
                double cz = (sz + 0.5) * lado;
                double dist = Math.hypot(cx - camX, cz - camZ);

                if (dist < b[0] || dist >= b[1]) {
                    continue;
                }

                // [DELTA] LAS QUE LOS CHUNKS YA CUBREN ENTERAS NO SE DIBUJAN. Tapar el terreno bueno
                // de vanilla con el LOD es el peor cambio posible: MEDIDO 30-10, con `desde=0` la
                // captura salio cubierta de bloques de 2 bloques con el bosque de verdad detras. (x_x)
                if (!fueraDeLosChunks(sx, sz, lado, camX, camZ, vistaBloques)) {
                    tapadasLocal++;
                    continue;
                }

                // Se pide ANTES de mirar si hay datos: la primera vez no los hay (el deposito acaba
                // de tirarlos) y sin pedirlo antes el pedido no llegaria nunca. Solo el nivel 0: es
                // el unico que el deposito tira por defecto. (o_-)
                if (nivel == 0 && pedidas.size() < MAX_PEDIDAS) {
                    pedidas.add(PedidoLod.claveDeBloque(sx * lado, sz * lado));
                }

                // [DELTA] (D1) EL RESPALDO: el primer nivel, de este hacia arriba, que tenga datos.
                int n = nivel;
                int px = sx;
                int pz = sz;

                while (n <= NIVEL_MAX) {
                    int syMin = LodSeccion.seccionDe(minY, n);
                    int syMax = LodSeccion.seccionDe(maxY, n);

                    if (almacen.hayColumna(n, px, pz, syMin, syMax)) {
                        break;
                    }

                    n++;
                    px = sx >> (n - nivel);
                    pz = sz >> (n - nivel);
                }

                if (n > NIVEL_MAX) {
                    // No hay datos en NINGUN nivel: esto si es un agujero, y se publica. (o_-)
                    huerfanas++;
                    continue;
                }

                elegidas.add(LodSeccion.clave(n, px, 0, pz));
            }
        }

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
    private static List<Long> presupuestar(Almacen almacen, Minecraft mc, Set<Long> candidatas,
                                           double camX, double camZ, int vistaBloques) {
        // [DELTA] Coste tipico por columna cuando no hay historial. MEDIDO 31-10 con el greedy:
        // nivel 0 ~9.800, nivel 1 ~7.700, nivel 2 ~5.000. (o_-)
        final int[] tipico = {9_800, 7_700, 5_000};

        List<Set<Long>> propios = new ArrayList<>();
        List<Set<Long>> padres = new ArrayList<>();

        for (int n = 0; n <= NIVEL_MAX; n++) {
            propios.add(new java.util.LinkedHashSet<>());
            padres.add(new java.util.LinkedHashSet<>());
        }

        for (long k : candidatas) {
            propios.get(LodSeccion.nivelDeClave(k)).add(k);
        }

        // El reparto se calcula sobre los niveles que de verdad hay (con BANDA0=0 no hay nivel 0, y
        // reservarle su 45 % dejaria al nivel 1 con el 30 % del presupuesto). (o_-)
        int activos = 0;

        for (int n = 0; n <= NIVEL_MAX; n++) {
            if (!propios.get(n).isEmpty()) {
                activos += REPARTO[Math.min(n, 2)];
            }
        }

        if (activos <= 0) {
            activos = 1;
        }

        Set<Long> plan = new java.util.LinkedHashSet<>();
        int[] gastado = new int[3];

        for (int n = 0; n <= NIVEL_MAX; n++) {
            int tope = (int) ((long) PRESUPUESTO * REPARTO[Math.min(n, 2)] / activos);

            // PADRES PRIMERO: lo que se cayo del nivel de al lado esta mas CERCA que los candidatos
            // propios de este. Si el presupuesto se acaba, lo que se pierde tiene que ser lo de
            // FUERA, nunca un agujero pegado al jugador. (x_x)
            List<Long> cola = new ArrayList<>(padres.get(n));
            cola.addAll(propios.get(n));

            for (long k : cola) {
                if (plan.contains(k)) {
                    continue;
                }

                int sx = LodSeccion.sxDeClave(k);
                int sz = LodSeccion.szDeClave(k);

                if (!fueraDeLosChunks(sx, sz, ladoBloques(n), camX, camZ, vistaBloques)) {
                    continue;   // vanilla ya lo cubre entero (o_-)
                }

                if (!almacen.hayColumna(n, sx, sz, LodSeccion.seccionDe(mc.level.getMinBuildHeight(), n),
                        LodSeccion.seccionDe(mc.level.getMaxBuildHeight() - 1, n))) {
                    // Subir de nivel no garantiza datos: el mip puede no estar todavia. (o_-)
                    subir(almacen, k, n, mc, camX, camZ, vistaBloques, padres);
                    continue;
                }

                Entrada cacheada = CACHE.get(k);
                int coste = cacheada != null && cacheada.vertices() > 0
                        ? cacheada.vertices()
                        : tipico[Math.min(n, 2)];

                if (gastado[Math.min(n, 2)] + coste <= tope) {
                    gastado[Math.min(n, 2)] += coste;
                    plan.add(k);
                } else {
                    // No cabe aqui: el PADRE dibuja esta area (mas grueso, menos detalle, sin hueco).
                    subir(almacen, k, n, mc, camX, camZ, vistaBloques, padres);
                }
            }
        }

        return cortar(plan, NIVEL_MAX);
    }

    /**
     * [DELTA] (2026-10-31, D1) Deja esta columna al primer nivel MAS GRUESO que tenga datos.
     *
     * <p>No basta con `n + 1`: los mips se construyen por celda y el padre puede no existir
     * todavia, asi que se sube hasta encontrar uno que si. Si no hay ninguno, es una huerfana y se
     * publica. (o_-)</p>
     */
    private static void subir(Almacen almacen, long k, int n, Minecraft mc,
                              double camX, double camZ, int vistaBloques,
                              List<Set<Long>> padres) {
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
        if (!fueraDeLosChunks(px, pz, ladoBloques(m), camX, camZ, vistaBloques)) {
            return;
        }

        padres.get(m).add(LodSeccion.clave(m, px, 0, pz));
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

        for (long k : elegidas) {
            int lvl = LodSeccion.nivelDeClave(k);
            int sx = LodSeccion.sxDeClave(k);
            int sz = LodSeccion.szDeClave(k);

            for (int f = lvl + 1; f <= nivelMax; f++) {
                if (elegidas.contains(LodSeccion.clave(f, sx >> (f - lvl), 0, sz >> (f - lvl)))) {
                    sobran.add(k);
                    break;
                }
            }
        }

        for (long k : sobran) {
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
                "almacen=%s nivel<=%d banda0=%d banda1=%d radio=%d columnas=%d reusadas=%d"
                        + " tapadas=%d sinDatos=%d huerfanas=%d saltadas=%d verts=%d ms=%d"
                        + " porNivel=%d/%d/%d cerca=%d lejos=%d",
                ON ? "on" : "off", NIVEL_MAX, BANDA0, BANDA1, RADIO, columnas, reusadas, tapadas,
                sinDatos, huerfanas, saltadas, vertices, ms,
                porNivel[0], porNivel[1], porNivel[2],
                masCerca == Integer.MAX_VALUE ? -1 : masCerca, masLejos);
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
