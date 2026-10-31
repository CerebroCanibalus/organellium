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
// EL LIMITE NO ES EL RADIO, ES LA ARENA: 16 MB son ~262.000 quads. Medido en papel con el terreno
// de superficie, una columna de nivel 1 gasta del orden de 2.000 quads (128 KB), asi que caben unas
// 120 columnas y el radio por defecto son 4 secciones (81 columnas). Subir de radio sin subir de
// NIVEL no cabe: para eso estan los mips (nivel 2 = 4 bloques por voxel = 4x menos geometria), que
// es el siguiente paso de A3. Se dice aqui para que nadie suba el radio y concluya "no cabe".
//
// SE RECONSTRUYE POCO A PROPOSITO: mesear 81 columnas son ~16 M de voxels visitados, y eso en el
// hilo de render se nota. Se reconstruye al CRUZAR de seccion (raro: cada 64 bloques) y como mucho
// cada `cada` ticks para recoger terreno nuevo. El numero se publica: si sube, la respuesta es
// mesear por columna y cachear, no bajar el radio. (x_x)
package team.visceral.organellium.render.lod;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;

import team.visceral.organellium.worldgen.almacen.Almacen;
import team.visceral.organellium.worldgen.almacen.Deposito;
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
    private static final int RADIO = Math.max(0, Integer.getInteger("organellium.lod.almacen.radio", 4));

    /** Nivel de mip que se dibuja. 1 = 2 bloques por voxel (nivel 0 no cabe ni de lejos). (o_-) */
    private static final int NIVEL = Math.max(1, Integer.getInteger("organellium.lod.almacen.nivel", 1));

    /** Cada cuantos FRAMES se recoge terreno nuevo, como mucho. 100 ~ 1,7 s a 60 fps. (o_-) */
    private static final int CADA = Math.max(1, Integer.getInteger("organellium.lod.almacen.cada", 100));

    /** Tope de vertices por columna: una columna normal no llega ni a la mitad. (o_-) */
    private static final int MAX_POR_COLUMNA = Integer.getInteger("organellium.lod.almacen.max", 60_000);

    /** Tope TOTAL de vertices: la mitad de la arena, que el resto es del LOD externo. (o_-) */
    private static final int PRESUPUESTO = (int) (LodMalla.ARENA_VERTICES / 2);

    /** Una columna subida: lo mismo que necesita `drawLodCell`. (o_-) */
    public record Pieza(int handle, double baseX, double baseZ, int secciones, int vertices) {
    }

    /** Sonda. */
    private static int columnas;
    private static int saltadas;
    private static long ms;
    private static int vertices;

    private static int ultimaSx = Integer.MIN_VALUE;
    private static int ultimaSz = Integer.MIN_VALUE;
    private static int ticks;

    private FuenteAlmacen() {
    }

    /**
     * Toca reconstruir? Al cambiar de seccion, o cada {@link #CADA} ticks para recoger lo nuevo.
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

    /**
     * Construye y SUBE las columnas alrededor del jugador.
     *
     * @return las piezas listas para dibujar (puede ser vacia)
     */
    public static List<Pieza> construir() {
        List<Pieza> piezas = new ArrayList<>();
        int[] centro = seccionJugador();

        if (centro == null) {
            return piezas;
        }

        int centroSx = centro[0];
        int centroSz = centro[1];
        Almacen almacen = Deposito.ver();

        if (almacen == null) {
            return piezas;
        }

        long t0 = System.nanoTime();
        Minecraft mc = Minecraft.getInstance();

        if (mc.level == null) {
            return piezas;
        }

        // La franja de altura del mundo, en secciones del nivel elegido. (o_-)
        int syMin = LodSeccion.seccionDe(mc.level.getMinBuildHeight(), NIVEL);
        int syMax = LodSeccion.seccionDe(mc.level.getMaxBuildHeight() - 1, NIVEL);

        int acumulado = 0;
        int dadas = 0;
        int noCaben = 0;

        int[] anillo = PaseadorCeldas.anillo(centroSx, centroSz, 0, RADIO);

        for (int i = 0; i < anillo.length; i += 2) {
            if (acumulado >= PRESUPUESTO) {
                break;   // la arena manda: se dejan las de FUERA, nunca las de al lado (o_-)
            }

            int sx = anillo[i];
            int sz = anillo[i + 1];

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
                    continue;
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

                piezas.add(new Pieza(handle, columna.get(0).origenX(), columna.get(0).origenZ(),
                        columna.size(), malla.nVertices()));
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

        columnas = dadas;
        saltadas = noCaben;
        ms = (System.nanoTime() - t0) / 1_000_000L;
        vertices = acumulado;

        return piezas;
    }

    /** Linea de sonda: QUE corrio, no solo que corrio. (o_-) */
    public static String report() {
        return String.format("almacen=%s nivel=%d radio=%d columnas=%d saltadas=%d verts=%d ms=%d",
                ON ? "on" : "off", NIVEL, RADIO, columnas, saltadas, vertices, ms);
    }

    /** Vertices de la ultima reconstruccion (para el resumen del renderer). (o_-) */
    public static int ultimosVertices() {
        return vertices;
    }
}
