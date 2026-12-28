// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// F3 - FUENTE GUARDADA (ediciones y estructuras ya generadas en disco). El anillo cercano lo da
// la foto en memoria (`MermaCercano`); mas alla, si el mundo tiene esa zona en sus ficheros de
// region, se lee el NBT del chunk (en segundo plano por el IOWorker del servidor) y se vuelca su
// superficie real (altura MOTION_BLOCKING + bloque/agua por columna) sobre la tesela. Asi una
// casa, una aldea o un arbol construido por el jugador aparecen en el lejano aunque no esten
// cargados. Donde no hay fichero (terreno virgen) manda el generador y sus reglas.
// No escribe nada en el mundo: solo lee el NBT y lo pasa a las rejillas de la tesela. (o_-)
package team.visceral.organellium.render.merma;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.ChunkStorage;
import net.minecraft.world.level.storage.LevelResource;

public final class MermaGuardado {

    public static final int LADO = 128;
    private static final int MAX_CACHE = 128;

    /** Volcado de una tesela desde disco (arrays de 128x128; -1/MIN = sin dato). (o_-) */
    public static final class Tile {
        final int x0;
        final int z0;
        final int[] altura;
        final byte[] tipo;
        final byte[] agua;
        int[] emisores = new int[0];
        int presentes;

        Tile(int x0, int z0) {
            this.x0 = x0;
            this.z0 = z0;
            int n = LADO * LADO;
            this.altura = new int[n];
            this.tipo = new byte[n];
            this.agua = new byte[n];
            java.util.Arrays.fill(this.altura, MermaCercano.MIN_SENTINELA);
            java.util.Arrays.fill(this.tipo, (byte) -1);
        }

        public boolean vacio() {
            return presentes == 0; // (o_-)
        }

        public boolean tiene(int xr, int zr) {
            if (xr < 0 || xr >= LADO || zr < 0 || zr >= LADO) {
                return false;
            }
            return tipo[xr + LADO * zr] >= 0; // (o_-)
        }

        public int alturaEn(int xr, int zr) {
            if (xr < 0 || xr >= LADO || zr < 0 || zr >= LADO) {
                return MermaCercano.MIN_SENTINELA;
            }
            return altura[xr + LADO * zr]; // (o_-)
        }

        public int tipoEn(int xr, int zr) {
            if (xr < 0 || xr >= LADO || zr < 0 || zr >= LADO) {
                return -1;
            }
            return tipo[xr + LADO * zr] & 0xFF; // (o_-)
        }

        public byte aguaEn(int xr, int zr) {
            if (xr < 0 || xr >= LADO || zr < 0 || zr >= LADO) {
                return 0;
            }
            return agua[xr + LADO * zr]; // (o_-)
        }

        /** Emisores de luz de la tesela: cuartetos (xr, zr, y, nivel) con xr/zr relativos. (o_-) */
        public int[] emisores() {
            return emisores; // (o_-)
        }
    }

    /** Lista creciente de emisores de luz de una tesela: (xr, zr, y, nivel). (o_-) */
    static final class Emisores {
        private static final int MAX = 256;
        int[] datos = new int[64];
        int n;

        void add(int xr, int zr, int y, int nivel) {
            if (n / 4 >= MAX) {
                return;
            }
            if (n + 4 > datos.length) {
                datos = java.util.Arrays.copyOf(datos, datos.length * 2);
            }
            datos[n++] = xr;
            datos[n++] = zr;
            datos[n++] = y;
            datos[n++] = nivel; // (o_-)
        }

        int[] aArray() {
            return java.util.Arrays.copyOf(datos, n); // (o_-)
        }
    }

    /** Nivel de emision (0..15) de un bloque por su nombre vanilla sin namespace. (o_-) */
    public static int nivelEmision(String id) {
        if (id == null) {
            return 0;
        }
        switch (id) {
            case "torch", "wall_torch", "end_rod" -> {
                return 14;
            }
            case "lantern", "glowstone", "sea_lantern", "shroomlight", "jack_o_lantern",
                    "campfire", "lava", "fire", "ochre_froglight", "verdant_froglight",
                    "pearlescent_froglight", "beacon", "conduit", "light",
                    "redstone_lamp" -> {
                return 15;
            }
            case "soul_torch", "soul_wall_torch", "soul_lantern", "soul_campfire",
                    "soul_fire", "crying_obsidian" -> {
                return 10;
            }
            case "glow_lichen", "enchanting_table" -> {
                return 7;
            }
            case "sea_pickle" -> {
                return 6;
            }
            case "amethyst_cluster" -> {
                return 5;
            }
            case "magma_block", "candle" -> {
                return 3;
            }
            case "brewing_stand" -> {
                return 1;
            }
            default -> {
                return 0;
            }
        }
    }

    private static final class Seccion {
        final String[] nombres;
        final long[] datos;
        final int bits;
        final int vpl;
        final long mascara;

        Seccion(String[] nombres, long[] datos, int bits) {
            this.nombres = nombres;
            this.datos = datos;
            this.bits = bits;
            this.vpl = bits > 0 ? 64 / bits : 1;
            this.mascara = bits > 0 ? ((1L << bits) - 1L) : 0L;
        }

        String nombre(int x, int y, int z) {
            if (nombres.length == 0) {
                return null;
            }
            if (bits == 0 || datos.length == 0) {
                return nombres[0]; // (o_-)
            }
            int idx = (x & 15) | ((z & 15) << 4) | ((y & 15) << 8);
            int palabra = idx / vpl;
            if (palabra < 0 || palabra >= datos.length) {
                return null;
            }
            int desp = (idx - palabra * vpl) * bits;
            int v = (int) ((datos[palabra] >>> desp) & mascara);
            return v >= 0 && v < nombres.length ? nombres[v] : null; // (o_-)
        }
    }

    private static final class SeccionLeida {
        final Seccion[] secciones;
        final int minSecY;
        final long[] hm;
        final int hmBits;
        final int hmVpl;
        final long hmMascara;

        SeccionLeida(Seccion[] secciones, int minSecY, long[] hm, int hmBits) {
            this.secciones = secciones;
            this.minSecY = minSecY;
            this.hm = hm;
            this.hmBits = hmBits;
            this.hmVpl = hmBits > 0 ? 64 / hmBits : 1;
            this.hmMascara = hmBits > 0 ? ((1L << hmBits) - 1L) : 0L;
        }
    }

    private final ChunkStorage storage;
    private final Path regionDir;
    private final int minY;
    private final int alturaMundo;
    private final Long2ObjectLinkedOpenHashMap<Tile> cache = new Long2ObjectLinkedOpenHashMap<>();
    private volatile int tilesLeidos;
    private volatile int chunksLeidos;
    private volatile int columnasLeidas;
    private volatile int emisoresLeidos;

    private MermaGuardado(ChunkStorage storage, Path regionDir, int minY, int alturaMundo) {
        this.storage = storage;
        this.regionDir = regionDir;
        this.minY = minY;
        this.alturaMundo = alturaMundo;
    }

    /** Crea el lector si el mundo es overworld y tiene carpeta `region`. (o_-) */
    public static MermaGuardado crear(ServerLevel sl, int minY, int alturaMundo) {
        if (sl == null || !Level.OVERWORLD.equals(sl.dimension())) {
            return null;
        }
        if (!team.visceral.organellium.glue.config.OrganelliumFlags
                .getBoolean("organellium.merma.guardado", true)) {
            return null;
        }
        try {
            Path raiz = sl.getServer().getWorldPath(LevelResource.ROOT);
            Path region = raiz.resolve("region");
            if (!Files.isDirectory(region)) {
                return null;
            }
            ChunkStorage st = sl.getChunkSource().chunkMap;
            return new MermaGuardado(st, region, minY, alturaMundo);
        } catch (Throwable t) {
            return null;
        }
    }

    public int tilesLeidos() {
        return tilesLeidos; // (o_-)
    }

    public int chunksLeidos() {
        return chunksLeidos; // (o_-)
    }

    public int columnasLeidas() {
        return columnasLeidas; // (o_-)
    }

    public int emisoresLeidos() {
        return emisoresLeidos; // (o_-)
    }

    /**
     * Devuelve la tesela leida de disco (cacheada) o null si no hay ningun chunk guardado en
     * ella. Los chunks ya cubiertos por la foto del anillo cargado se saltan (esa foto es mas
     * nueva que el disco). (o_-)
     */
    public Tile tile(int x0, int z0, MermaCercano.Mapa cercano) {
        long clave = claveTile(x0, z0);
        Tile t = mirar(clave);
        if (t != null) {
            return t.vacio() ? null : t;
        }
        Tile nuevo = new Tile(x0, z0);
        Emisores em = new Emisores();
        int cx0 = Math.floorDiv(x0, 16);
        int cz0 = Math.floorDiv(z0, 16);
        Map<Long, int[]> cabeceras = new HashMap<>();
        for (int dz = 0; dz < LADO / 16; dz++) {
            for (int dx = 0; dx < LADO / 16; dx++) {
                int cx = cx0 + dx;
                int cz = cz0 + dz;
                if (cercano != null && cercano.dentro(cx * 16, cz * 16)
                        && cercano.dentro(cx * 16 + 15, cz * 16 + 15)) {
                    continue;
                }
                int rx = Math.floorDiv(cx, 32);
                int rz = Math.floorDiv(cz, 32);
                long kReg = ((long) rx << 32) ^ (rz & 0xFFFFFFFFL);
                int[] off = cabeceras.get(kReg);
                if (off == null) {
                    off = leerCabecera(rx, rz);
                    cabeceras.put(kReg, off);
                }
                if (off == null) {
                    continue;
                }
                int idx = (cx & 31) + (cz & 31) * 32;
                if ((off[idx] & 0xFFFFFF) == 0) {
                    continue;
                }
                CompoundTag tag = leerTag(cx, cz);
                if (tag == null) {
                    continue;
                }
                int n = volcarTag(tag, cx, cz, x0, z0, nuevo.altura, nuevo.tipo, nuevo.agua,
                        minY, alturaMundo, em);
                if (n > 0) {
                    nuevo.presentes += n;
                    chunksLeidos++;
                    columnasLeidas += n;
                }
            }
        }
        nuevo.emisores = em.aArray();
        emisoresLeidos += em.n / 4;
        if (nuevo.presentes > 0) {
            tilesLeidos++;
        }
        t = guardar(clave, nuevo);
        return t.vacio() ? null : t;
    }

    private static long claveTile(int x0, int z0) {
        return ((long) (x0 / LADO) << 32) ^ ((z0 / LADO) & 0xFFFFFFFFL); // (o_-)
    }

    private synchronized Tile mirar(long clave) {
        return cache.get(clave); // (o_-)
    }

    private synchronized Tile guardar(long clave, Tile nuevo) {
        Tile existente = cache.getAndMoveToFirst(clave);
        if (existente != null) {
            return existente; // (o_-)
        }
        cache.putAndMoveToFirst(clave, nuevo);
        if (cache.size() > MAX_CACHE) {
            cache.removeLast();
        }
        return nuevo;
    }

    /** true si la tesela ya se leyo de disco (aunque no tuviera nada). (o_-) */
    public synchronized boolean yaLeido(int x0, int z0) {
        return cache.containsKey(claveTile(x0, z0)); // (o_-)
    }

    /** Tile ya leida y no vacia, o null (NO toca disco; lo usa el hilo de malla). (o_-) */
    public synchronized Tile cache(int x0, int z0) {
        long clave = claveTile(x0, z0);
        Tile t = cache.getAndMoveToFirst(clave);
        if (t == null || t.vacio()) {
            return null;
        }
        return t;
    }

    private int[] leerCabecera(int rx, int rz) {
        Path p = regionDir.resolve("r." + rx + "." + rz + ".mca");
        if (!Files.isRegularFile(p)) {
            return null;
        }
        try (RandomAccessFile raf = new RandomAccessFile(p.toFile(), "r")) {
            byte[] b = new byte[4096];
            raf.readFully(b);
            int[] off = new int[1024];
            ByteBuffer bb = ByteBuffer.wrap(b);
            for (int i = 0; i < 1024; i++) {
                off[i] = bb.getInt(i * 4);
            }
            return off;
        } catch (Throwable t) {
            return null;
        }
    }

    private CompoundTag leerTag(int cx, int cz) {
        try {
            return storage.read(new ChunkPos(cx, cz)).get(3, TimeUnit.SECONDS).orElse(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Vuelca la superficie de un chunk a los arrays de la tesela. Devuelve cuantas columnas
     * escribio (0 si el chunk no tiene los datos que se necesitan). (o_-)
     */
    public static int volcarTag(CompoundTag tag, int cx, int cz, int x0, int z0,
                                int[] altura, byte[] tipo, byte[] agua,
                                int minY, int alturaMundo) {
        return volcarTag(tag, cx, cz, x0, z0, altura, tipo, agua, minY, alturaMundo, null);
    }

    public static int volcarTag(CompoundTag tag, int cx, int cz, int x0, int z0,
                                int[] altura, byte[] tipo, byte[] agua,
                                int minY, int alturaMundo, Emisores emisores) {
        if (tag == null || !tag.contains("sections", 9)) {
            return 0;
        }
        CompoundTag hmTag = tag.getCompound("Heightmaps");
        long[] hm = hmTag.getLongArray("MOTION_BLOCKING");
        if (hm.length == 0) {
            hm = hmTag.getLongArray("WORLD_SURFACE");
        }
        if (hm.length == 0) {
            return 0;
        }
        int hmBits = ceillog2(alturaMundo + 1);
        int hmVpl = 64 / hmBits;
        long hmMask = (1L << hmBits) - 1L;
        int minSecY = Math.floorDiv(minY, 16);
        int nSec = alturaMundo / 16 + 1;
        Seccion[] secciones = new Seccion[nSec];
        ListTag lista = tag.getList("sections", 10);
        for (int i = 0; i < lista.size(); i++) {
            CompoundTag sec = lista.getCompound(i);
            int sy = sec.getByte("Y");
            int si = sy - minSecY;
            if (si < 0 || si >= nSec) {
                continue;
            }
            CompoundTag bs = sec.getCompound("block_states");
            ListTag pal = bs.getList("palette", 10);
            int np = pal.size();
            if (np == 0) {
                continue;
            }
            String[] nombres = new String[np];
            for (int k = 0; k < np; k++) {
                String id = pal.getCompound(k).getString("Name");
                int dos = id.indexOf(':');
                nombres[k] = dos >= 0 ? id.substring(dos + 1) : id;
            }
            int bits = 0;
            long[] datos = new long[0];
            if (np > 1) {
                bits = Math.max(4, ceillog2(np));
                if (bs.contains("data", 12)) {
                    datos = bs.getLongArray("data");
                }
            }
            secciones[si] = new Seccion(nombres, datos, bits);
        }
        int bx0 = cx * 16;
        int bz0 = cz * 16;
        int escritas = 0;
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int xr = bx0 + lx - x0;
                int zr = bz0 + lz - z0;
                if (xr < 0 || xr >= LADO || zr < 0 || zr >= LADO) {
                    continue;
                }
                int idxHm = lx + lz * 16;
                int palabra = idxHm / hmVpl;
                if (palabra >= hm.length) {
                    continue;
                }
                int desp = (idxHm - palabra * hmVpl) * hmBits;
                int valor = (int) ((hm[palabra] >>> desp) & hmMask);
                int h = valor + minY;
                if (h <= minY) {
                    continue;
                }
                int topY = h - 1;
                String nombre = nombreEn(secciones, minSecY, secciones.length,
                        bx0 + lx, topY, bz0 + lz);
                if (nombre == null || esAire(nombre)) {
                    continue;
                }
                int idx = xr + LADO * zr;
                if (esAgua(nombre)) {
                    int fy = topY - 1;
                    String suelo = null;
                    int limite = Math.max(minY, topY - 64);
                    while (fy >= limite) {
                        String s = nombreEn(secciones, minSecY, secciones.length,
                                bx0 + lx, fy, bz0 + lz);
                        if (s != null && !esAire(s) && !esAgua(s)) {
                            suelo = s;
                            break;
                        }
                        fy--;
                    }
                    if (suelo == null) {
                        continue;
                    }
                    altura[idx] = fy + 1;
                    tipo[idx] = (byte) MermaCercano.tipoDeNombre(suelo);
                    agua[idx] = 1;
                    escritas++;
                } else {
                    int yCara = "snow".equals(nombre) ? topY : topY + 1;
                    altura[idx] = yCara;
                    tipo[idx] = (byte) MermaCercano.tipoDeNombre(nombre);
                    agua[idx] = 0;
                    escritas++;
                }
            }
        }
        if (emisores != null) {
            // Emisores de luz cerca de la superficie (evita cuevas/lava profunda). (o_-)
            int tileX = bx0 - x0;
            int tileZ = bz0 - z0;
            int hMin = Integer.MAX_VALUE;
            for (int lz = 0; lz < 16; lz++) {
                int zr = tileZ + lz;
                if (zr < 0 || zr >= LADO) {
                    continue;
                }
                for (int lx = 0; lx < 16; lx++) {
                    int xr = tileX + lx;
                    if (xr < 0 || xr >= LADO) {
                        continue;
                    }
                    int h = altura[xr + LADO * zr];
                    if (h != MermaCercano.MIN_SENTINELA && h < hMin) {
                        hMin = h;
                    }
                }
            }
            if (hMin != Integer.MAX_VALUE) {
                for (int si = 0; si < secciones.length; si++) {
                    Seccion s = secciones[si];
                    if (s == null || s.nombres.length == 0) {
                        continue;
                    }
                    int yBase = (si + minSecY) * 16;
                    if (yBase + 15 < hMin - 6) {
                        continue;
                    }
                    boolean hay = false;
                    for (int k = 0; k < s.nombres.length; k++) {
                        if (nivelEmision(s.nombres[k]) >= 8) {
                            hay = true;
                            break;
                        }
                    }
                    if (!hay) {
                        continue;
                    }
                    for (int ly = 0; ly < 16; ly++) {
                        int y = yBase + ly;
                        for (int lz = 0; lz < 16; lz++) {
                            int zr = tileZ + lz;
                            if (zr < 0 || zr >= LADO) {
                                continue;
                            }
                            for (int lx = 0; lx < 16; lx++) {
                                int xr = tileX + lx;
                                if (xr < 0 || xr >= LADO) {
                                    continue;
                                }
                                int h = altura[xr + LADO * zr];
                                if (h == MermaCercano.MIN_SENTINELA) {
                                    continue;
                                }
                                if (y < h - 6 || y > h + 12) {
                                    continue;
                                }
                                int nivel = nivelEmision(s.nombre(lx, y, lz));
                                if (nivel >= 8) {
                                    emisores.add(xr, zr, y, nivel);
                                }
                            }
                        }
                    }
                }
            }
        }
        return escritas;
    }

    private static String nombreEn(Seccion[] secciones, int minSecY, int nSec,
                                   int wx, int y, int wz) {
        int sy = Math.floorDiv(y, 16) - minSecY;
        if (sy < 0 || sy >= nSec) {
            return null;
        }
        Seccion s = secciones[sy];
        if (s == null) {
            return null;
        }
        return s.nombre(wx & 15, y, wz & 15);
    }

    private static boolean esAire(String nombre) {
        return "air".equals(nombre) || "cave_air".equals(nombre) || "void_air".equals(nombre); // (o_-)
    }

    private static boolean esAgua(String nombre) {
        return "water".equals(nombre) || "bubble_column".equals(nombre); // (o_-)
    }

    private static int ceillog2(int v) {
        int r = 0;
        int n = Math.max(1, v - 1);
        while (n > 0) {
            n >>= 1;
            r++;
        }
        return r;
    }

    /** Extra: usado por tests para no exponer Tag internals. (o_-) */
    public static int columnasDeTag(CompoundTag tag) {
        int[] a = new int[LADO * LADO];
        byte[] t = new byte[LADO * LADO];
        byte[] g = new byte[LADO * LADO];
        java.util.Arrays.fill(a, MermaCercano.MIN_SENTINELA);
        java.util.Arrays.fill(t, (byte) -1);
        int cx = tag.getInt("xPos");
        int cz = tag.getInt("zPos");
        return volcarTag(tag, cx, cz, cx * 16, cz * 16, a, t, g, -64, 384);
    }
}
