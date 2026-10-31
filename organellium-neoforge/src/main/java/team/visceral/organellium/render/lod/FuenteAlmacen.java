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
     * vertices porque no hay datos) y pide TODAS sus celdas: 28 celdas x 12,58 MB = **352 MB** con
     * un presupuesto de 256 => el almacen empieza a desalojar justo lo que acaba de guardar. El
     * tope ata la memoria a lo que se puede dibujar de verdad. (x_x)</p>
     */
    private static final int MAX_PEDIDAS =
            Math.max(1, Integer.getInteger("organellium.lod.almacen.pedidas", 12));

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

    /** [DELTA] (D1) Distancia de la columna mas lejana dibujada en la ultima pasada, en bloques. */
    private static int extensionReal;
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

        // Contadores de la pasada (compartidos por las tres bandas). (o_-)
        acumulado = 0;
        dadas = 0;
        noCaben = 0;
        vacias = 0;
        tapadasLocal = 0;
        reusadas = 0;   // POR PASA, no acumulado: si no, la sonda no dice nada (o_-)

        // El pedido de nivel 0 es UNO para toda la pasada (el deposito conserva las celdas que el
        // LOD dibuja a 1 bloque por voxel). (o_-)
        Set<Long> pedidas = new HashSet<>();

        // [DELTA] (2026-10-31, D1) EL REPARTO SE CALCULA ENTRE LAS BANDAS QUE EXISTEN. Con BANDA0=0
        // la banda del nivel 0 esta vacia, y si aun asi se le reservara su 45 % el nivel 1 se
        // quedaria con el 30 % del presupuesto: MEDIDO 31-10, 12 columnas en vez de 40. (x_x)
        int activos = 0;

        for (int nivel = 0; nivel <= NIVEL_MAX; nivel++) {
            float[] b = banda(nivel, vistaBloques);

            if (b[1] > b[0]) {
                activos += REPARTO[Math.min(nivel, 2)];
            }
        }

        if (activos <= 0) {
            activos = 1;
        }

        for (int nivel = 0; nivel <= NIVEL_MAX; nivel++) {
            float[] banda = banda(nivel, vistaBloques);

            if (banda[1] <= banda[0]) {
                continue;   // banda vacia: no hay nada que dibujar a este nivel (o_-)
            }

            int tope = (int) ((long) PRESUPUESTO * REPARTO[Math.min(nivel, 2)] / activos);

            construirNivel(nivel, banda[0], banda[1], tope, piezas, almacen, mc, camX, camZ,
                    vistaBloques, pedidas);

            if (acumulado >= PRESUPUESTO) {
                break;   // la arena manda: se dejan las de FUERA, nunca las de al lado (o_-)
            }
        }

        // [DELTA] (2026-10-31, D1) LA EXTENSION REAL: la distancia de la columna mas lejana que se
        // DIBUJO (no el radio teorico). Es lo que ata la niebla a la geometria que existe. (o_-)
        int lejos = 0;
        for (Pieza p : piezas) {
            double dx = p.baseX() + 16.0 - camX;
            double dz = p.baseZ() + 16.0 - camZ;
            lejos = Math.max(lejos, (int) Math.hypot(dx, dz));
        }
        extensionReal = lejos;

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

    /** Una banda de un nivel. Ver {@link #construir}. (o_-) */
    private static void construirNivel(int nivel, float desde, float hasta, int tope,
                                       List<Pieza> piezas, Almacen almacen, Minecraft mc,
                                       double camX, double camZ, int vistaBloques,
                                       Set<Long> pedidas) {
        int centroSx = LodSeccion.seccionDe(Mth.floor(mc.player.getX()), nivel);
        int centroSz = LodSeccion.seccionDe(Mth.floor(mc.player.getZ()), nivel);

        // La franja de altura del mundo, en secciones de ESTE nivel. (o_-)
        int syMin = LodSeccion.seccionDe(mc.level.getMinBuildHeight(), nivel);
        int syMax = LodSeccion.seccionDe(mc.level.getMaxBuildHeight() - 1, nivel);

        int lado = ladoBloques(nivel);
        int[] anillo = PaseadorCeldas.anillo(centroSx, centroSz, 0, RADIO);

        // El tope es POR BANDA, no global: si se comparara contra el acumulado total, el nivel 1
        // empezaria ya pasado de su tope (el nivel 0 lo dejo lleno) y no dibujaria nada. (x_x)
        int base = acumulado;

        for (int i = 0; i < anillo.length; i += 2) {
            if (acumulado - base >= tope) {
                break;   // el tope de ESTA banda: lo que sobra es para los niveles de mas lejos (o_-)
            }

            int sx = anillo[i];
            int sz = anillo[i + 1];

            // La distancia al CENTRO de la seccion decide a que banda pertenece. (o_-)
            double cx = (sx + 0.5) * lado;
            double cz = (sz + 0.5) * lado;
            double dist = Math.hypot(cx - camX, cz - camZ);

            if (dist < desde || dist >= hasta) {
                continue;
            }

            long claveColumna = LodSeccion.clave(nivel, sx, 0, sz);

            // [DELTA] LAS QUE LOS CHUNKS YA CUBREN ENTERAS NO SE DIBUJAN. Tapar el terreno bueno de
            // vanilla con el LOD es el peor cambio posible: MEDIDO 30-10, con `desde=0` la captura
            // salio cubierta de bloques de 2 bloques con el bosque de verdad detras. (x_x)
            if (!fueraDeLosChunks(sx, sz, lado, camX, camZ, vistaBloques)) {
                tapadasLocal++;
                continue;
            }

            // Se pide ANTES de mirar si hay datos: la primera vez no los hay (el deposito acaba de
            // tirarlos), y sin pedirlo antes el pedido no llegaria nunca. (o_-)
            // Solo el nivel 0: es el unico que el deposito tira por defecto.
            if (nivel == 0 && pedidas.size() < MAX_PEDIDAS) {
                pedidas.add(PedidoLod.claveDeBloque(sx * lado, sz * lado));
            }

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
                        + " tapadas=%d sinDatos=%d saltadas=%d verts=%d ms=%d",
                ON ? "on" : "off", NIVEL_MAX, BANDA0, BANDA1, RADIO, columnas, reusadas, tapadas,
                sinDatos, saltadas, vertices, ms);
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
