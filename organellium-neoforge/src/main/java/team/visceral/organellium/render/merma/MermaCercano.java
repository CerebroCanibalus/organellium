// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// FOTOGRAFIA DEL ANILLO CERCANO (chunks que el cliente YA tiene). MERMA dibuja el terreno lejano
// con el campo de densidad a paso s; en la frontera con los chunks vanilla eso puede diferir unos
// bloques de altura y de bloque superficial. Esta foto lee el mundo CARGADO (hilo de render) y da
// altura real, block id mapeado a la paleta y agua por columna; el trabajador la usa en las
// muestras que caen dentro (y en un margen de una celda fuera) para empalmar la costura.
// No es un segundo mundo ni se guarda en disco: se rehace en pedazos por frames desde el cliente.
// (o_-)
package team.visceral.organellium.render.merma;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

public final class MermaCercano {

    public static final int MIN_SENTINELA = Integer.MIN_VALUE;
    /** Emisores de los chunks cargados para alumbrar el MERMA junto al borde del anillo. (o_-) */
    private static final boolean LUZ_CERCA = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.merma.luzCerca", true);

    private MermaCercano() {
    }

    /** Foto inmutable del anillo cargado; indices en bloques de mundo. (o_-) */
    public static final class Mapa {
        private final int minX;
        private final int minZ;
        private final int ladoX;
        private final int ladoZ;
        private final int[] altura;
        private final byte[] tipo;
        private final byte[] agua;
        private final int version;
        private final int[] emisores;

        public Mapa(int minX, int minZ, int ladoX, int ladoZ,
                    int[] altura, byte[] tipo, byte[] agua, int version, int[] emisores) {
            this.minX = minX;
            this.minZ = minZ;
            this.ladoX = ladoX;
            this.ladoZ = ladoZ;
            this.altura = altura;
            this.tipo = tipo;
            this.agua = agua;
            this.version = version;
            this.emisores = emisores == null ? new int[0] : emisores;
        }

        /** Emisores del anillo (x, z, y, nivel) absolutos. (o_-) */
        public int[] emisores() {
            return emisores; // (o_-)
        }

        /** Emisores dentro de la tesela (x0,z0,lado) con margen, o null si no hay. (o_-) */
        public int[] emisoresEn(int x0, int z0, int lado, int margen) {
            if (emisores.length == 0) {
                return null;
            }
            int minx = x0 - margen;
            int minz = z0 - margen;
            int maxx = x0 + lado + margen;
            int maxz = z0 + lado + margen;
            int[] out = new int[emisores.length];
            int p = 0;
            for (int k = 0; k + 3 < emisores.length; k += 4) {
                int x = emisores[k];
                int z = emisores[k + 1];
                if (x < minx || x > maxx || z < minz || z > maxz) {
                    continue;
                }
                out[p++] = x;
                out[p++] = z;
                out[p++] = emisores[k + 2];
                out[p++] = emisores[k + 3];
            }
            return p == 0 ? null : java.util.Arrays.copyOf(out, p); // (o_-)
        }

        public int version() {
            return version;
        }

        public int minX() {
            return minX;
        }

        public int minZ() {
            return minZ;
        }

        public int maxX() {
            return minX + ladoX - 1;
        }

        public int maxZ() {
            return minZ + ladoZ - 1;
        }

        /** true si (x,z) cae dentro de la foto. (o_-) */
        public boolean dentro(int x, int z) {
            return x >= minX && x < minX + ladoX && z >= minZ && z < minZ + ladoZ;
        }

        /** Altura de la cara superior en (x,z), o MIN si no hay dato. (o_-) */
        public int alturaEn(int x, int z) {
            if (!dentro(x, z)) {
                return MIN_SENTINELA;
            }
            return altura[(x - minX) + ladoX * (z - minZ)];
        }

        public byte tipoEn(int x, int z) {
            if (!dentro(x, z)) {
                return -1;
            }
            int idx = (x - minX) + ladoX * (z - minZ);
            if (altura[idx] == MIN_SENTINELA) {
                return -1; // sin altura real = sin dato (chunk ausente en la foto). (o_-)
            }
            return tipo[idx];
        }

        public byte aguaEn(int x, int z) {
            if (!dentro(x, z)) {
                return 0;
            }
            return agua[(x - minX) + ladoX * (z - minZ)];
        }

        /**
         * [DELTA] MERMA (2026-12-24) SOLAPE: true si TODOS los chunks de la tesela (x0,z0,lado)
         * tienen dato en la foto (estan cargados). El gestor salta esas teselas (vanilla las
         * cubre) y dibuja las incompletas para tapar los huecos del anillo sin solaparse en las
         * completas. Se sondea una columna por chunk (esquina 0,0). (o_-)
         */
        public boolean teselaCompleta(int x0, int z0, int lado) {
            int c0x = Math.floorDiv(x0, 16);
            int c0z = Math.floorDiv(z0, 16);
            int n = Math.max(1, lado / 16);
            for (int dz = 0; dz < n; dz++) {
                for (int dx = 0; dx < n; dx++) {
                    if (!chunkConDato(c0x + dx, c0z + dz)) {
                        return false; // (o_-)
                    }
                }
            }
            return true; // (o_-)
        }

        private boolean chunkConDato(int cx, int cz) {
            return alturaEn(cx * 16, cz * 16) != MIN_SENTINELA; // (o_-)
        }

        /** Coordenada clampada a la foto (para extender la costura una celda fuera). (o_-) */
        public int clampX(int x) {
            return Math.max(minX, Math.min(minX + ladoX - 1, x));
        }

        public int clampZ(int z) {
            return Math.max(minZ, Math.min(minZ + ladoZ - 1, z));
        }
    }

    /**
     * Constructor por pedazos: cada llamada a `avanzar` fotografia unos chunks y devuelve true
     * cuando el mapa esta completo. Se llama en el hilo de render. (o_-)
     */
    public static final class Constructor {
        private final ClientLevel level;
        private final int minCx;
        private final int minCz;
        private final int chunksX;
        private final int chunksZ;
        private final int minX;
        private final int minZ;
        private final int ladoX;
        private final int ladoZ;
        private final int[] altura;
        private final byte[] tipo;
        private final byte[] agua;
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private int[] emisores = new int[0];
        private int nEmisores;
        private int cursor;
        private int faltan;

        private void addEmisor(int wx, int wz, int y, int nivel) {
            if (nEmisores / 4 >= 512) {
                return;
            }
            if (nEmisores + 4 > emisores.length) {
                emisores = java.util.Arrays.copyOf(emisores,
                        Math.max(32, emisores.length * 2));
            }
            emisores[nEmisores++] = wx;
            emisores[nEmisores++] = wz;
            emisores[nEmisores++] = y;
            emisores[nEmisores++] = nivel; // (o_-)
        }

        public Constructor(ClientLevel level, int centroCx, int centroCz, int radio) {
            this.level = level;
            int c = Math.max(1, radio);
            int scan = Math.min(48, c + 8);
            int[] b = limitesCargados(level, centroCx, centroCz, scan);
            this.minCx = b == null ? centroCx : b[0];
            this.minCz = b == null ? centroCz : b[1];
            int maxCx = b == null ? centroCx : b[2];
            int maxCz = b == null ? centroCz : b[3];
            this.chunksX = maxCx - minCx + 1;
            this.chunksZ = maxCz - minCz + 1;
            this.minX = minCx * 16;
            this.minZ = minCz * 16;
            this.ladoX = chunksX * 16;
            this.ladoZ = chunksZ * 16;
            int n = ladoX * ladoZ;
            this.altura = new int[n];
            this.tipo = new byte[n];
            this.agua = new byte[n];
            java.util.Arrays.fill(this.altura, MIN_SENTINELA);
            // [DELTA] MERMA (2026-12-23): chunk ausente = SIN DATO (tipo -1), no GRASS (0):
            // antes los huecos de la foto dentro de su rectangulo se pintaban como pasto/agua
            // inventada en vez de caer al generador DFCL. (o_-)
            java.util.Arrays.fill(this.tipo, (byte) -1);
            cursor = 0;
        }

        /**
         * Busca el rectangulo de chunks realmente cargados alrededor del centro (escaneo barato
         * de punteros). Asi la foto cubre justo lo que el cliente tiene y no inventa huecos fuera
         * de la vista del servidor. (o_-)
         */
        public static int[] limitesCargados(ClientLevel level, int cx, int cz, int radio) {
            int minX = Integer.MAX_VALUE;
            int minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE;
            int maxZ = Integer.MIN_VALUE;
            try {
                for (int dz = -radio; dz <= radio; dz++) {
                    for (int dx = -radio; dx <= radio; dx++) {
                        if (level.getChunkSource().getChunk(cx + dx, cz + dz,
                                ChunkStatus.FULL, false) != null) {
                            minX = Math.min(minX, cx + dx);
                            maxX = Math.max(maxX, cx + dx);
                            minZ = Math.min(minZ, cz + dz);
                            maxZ = Math.max(maxZ, cz + dz);
                        }
                    }
                }
            } catch (Throwable t) {
                return null;
            }
            if (minX > maxX || minZ > maxZ) {
                return null;
            }
            return new int[]{minX, minZ, maxX, maxZ};
        }

        /** Avanza hasta `maxChunks` chunks; true cuando termina la foto. (o_-) */
        public boolean avanzar(int maxChunks) {
            int total = chunksX * chunksZ;
            int hechos = 0;
            while (cursor < total && hechos < maxChunks) {
                int cx = minCx + (cursor % chunksX);
                int cz = minCz + (cursor / chunksX);
                fotografiarChunk(cx, cz);
                cursor++;
                hechos++;
            }
            return cursor >= total;
        }

        public boolean listo() {
            return cursor >= chunksX * chunksZ;
        }

        public int faltan() {
            return faltan;
        }

        public Mapa mapa(int version) {
            int[] propios = java.util.Arrays.copyOf(emisores, nEmisores);
            // [DELTA] MERMA (2026-12-23) item 2: los emisores del anillo salen de la MISMA lista
            // que usa LUMINA (`SectionEmitters`, secciones al dia dentro de la foto) y se fusionan
            // por posicion con el barrido de la foto (que cubre lo que LUMINA no alcanza). (o_-)
            int[] lum = MermaLuzLumina.emisoresEn(minX, minZ, ladoX, ladoZ);
            int[] todos = MermaLuzLumina.fusionar(lum, propios);
            return new Mapa(minX, minZ, ladoX, ladoZ, altura, tipo, agua, version,
                    todos == null ? new int[0] : todos);
        }

        private void fotografiarChunk(int cx, int cz) {
            LevelChunk ch;
            try {
                ch = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
            } catch (Throwable t) {
                ch = null;
            }
            if (ch == null) {
                faltan++;
                return;
            }
            int bx0 = cx * 16;
            int bz0 = cz * 16;
            int minY = level.getMinBuildHeight();
            int hMin = Integer.MAX_VALUE;
            int hMax = Integer.MIN_VALUE;
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int idx = (bx0 + lx - minX) + ladoX * (bz0 + lz - minZ);
                    int h = ch.getHeight(Heightmap.Types.MOTION_BLOCKING, lx, lz);
                    if (h <= minY) {
                        continue;
                    }
                    if (h < hMin) {
                        hMin = h;
                    }
                    if (h > hMax) {
                        hMax = h;
                    }
                    int topY = h - 1;
                    int wx = bx0 + lx;
                    int wz = bz0 + lz;
                    BlockState st = ch.getBlockState(pos.set(wx, topY, wz));
                    if (st.isAir()) {
                        continue;
                    }
                    if (st.is(Blocks.LAVA)) {
                        // lava superficial: cara de arriba y tipo LAVA (no agua). (o_-)
                        altura[idx] = topY + 1;
                        tipo[idx] = (byte) tipoDeBloque(st);
                        agua[idx] = 0;
                        continue;
                    }
                    if (!st.getFluidState().isEmpty()) {
                        // columna de agua: altura del FONDO y tipo del fondo. (o_-)
                        int hf = ch.getHeight(Heightmap.Types.OCEAN_FLOOR, lx, lz);
                        int fy = hf - 1;
                        if (fy < minY) {
                            continue;
                        }
                        BlockState fst = ch.getBlockState(pos.set(wx, fy, wz));
                        if (fst.isAir() || !fst.getFluidState().isEmpty()) {
                            continue;
                        }
                        altura[idx] = hf;
                        tipo[idx] = (byte) tipoDeBloque(fst);
                        agua[idx] = 1;
                        continue;
                    }
                    if (st.getBlock() instanceof SnowLayerBlock) {
                        // capa de nieve: la cara de arriba sigue siendo la del suelo. (o_-)
                        int capas = 1;
                        try {
                            capas = st.getValue(SnowLayerBlock.LAYERS);
                        } catch (Throwable t) {
                            capas = 1;
                        }
                        altura[idx] = capas >= 8 ? topY + 1 : topY;
                        tipo[idx] = (byte) MermaPaleta.SNOW;
                        continue;
                    }
                    altura[idx] = topY + 1;
                    tipo[idx] = (byte) tipoDeBloque(st);
                }
            }
            if (LUZ_CERCA && hMin != Integer.MAX_VALUE) {
                // emisores cerca de la superficie en los chunks cargados (antorcha/linterna/lava). (o_-)
                LevelChunkSection[] secs = ch.getSections();
                for (int si = 0; si < secs.length; si++) {
                    LevelChunkSection sec = secs[si];
                    if (sec == null || sec.hasOnlyAir()) {
                        continue;
                    }
                    int yBase = minY + si * 16;
                    if (yBase + 15 < hMin - 6 || yBase > hMax + 12) {
                        continue;
                    }
                    if (!sec.maybeHas(MermaCercano::esEmisor)) {
                        continue;
                    }
                    for (int ly = 0; ly < 16; ly++) {
                        int y = yBase + ly;
                        for (int lz = 0; lz < 16; lz++) {
                            int wz = bz0 + lz;
                            for (int lx = 0; lx < 16; lx++) {
                                int nivel = nivelEmisor(sec.getBlockState(lx, ly, lz));
                                if (nivel < 8) {
                                    continue;
                                }
                                int h = ch.getHeight(Heightmap.Types.MOTION_BLOCKING, lx, lz);
                                if (y < h - 6 || y > h + 12) {
                                    continue;
                                }
                                addEmisor(bx0 + lx, wz, y, nivel);
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * [DELTA] MERMA (2026-12-24) LAGAZOS: cache por Block del nivel de emision. La foto recorre
     * secciones enteras (4.096 bloques) con `nivelEmisor` cuando `maybeHas` da positivo; antes
     * cada bloque hacia `BuiltInRegistries.BLOCK.getKey` + `getPath` (String). (o_-)
     */
    private static final java.util.concurrent.ConcurrentHashMap<
            net.minecraft.world.level.block.Block, Integer> NIVEL_BLOQUE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Nivel de luz de un bloque cargado segun la misma tabla que los chunks guardados. (o_-) */
    public static int nivelEmisor(BlockState st) {
        if (st == null || st.isAir()) {
            return 0;
        }
        try {
            return NIVEL_BLOQUE.computeIfAbsent(st.getBlock(), b -> {
                try {
                    return MermaGuardado.nivelEmision(
                            BuiltInRegistries.BLOCK.getKey(b).getPath());
                } catch (Throwable t) {
                    return 0; // (o_-)
                }
            });
        } catch (Throwable t) {
            return 0; // (o_-)
        }
    }

    private static boolean esEmisor(BlockState st) {
        return nivelEmisor(st) >= 8; // (o_-)
    }

    /** Mapea un estado del mundo cargado al tipo de paleta de MERMA. (o_-) */
    public static int tipoDeBloque(BlockState st) {
        String id = "";
        try {
            id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
        } catch (Throwable t) {
            id = "";
        }
        return tipoDeNombre(id);
    }

    /** Mapea el nombre de un bloque vanilla (sin namespace) al tipo de paleta. (o_-) */
    public static int tipoDeNombre(String id) {
        if (id == null) {
            return MermaPaleta.STONE;
        }
        if (id.equals("lava")) {
            return MermaPaleta.LAVA;
        }
        if (id.endsWith("_leaves") || id.endsWith("_log") || id.endsWith("_wood")
                || id.endsWith("_stem") || id.endsWith("_hyphae") || id.equals("mangrove_roots")) {
            return MermaPaleta.COPA;
        }
        if (id.equals("grass_block")) {
            return MermaPaleta.GRASS;
        }
        if (id.equals("snow") || id.equals("snow_block") || id.equals("powder_snow")) {
            return MermaPaleta.SNOW;
        }
        if (id.equals("sand")) {
            return MermaPaleta.SAND;
        }
        if (id.equals("red_sand")) {
            return MermaPaleta.RED_SAND;
        }
        if (id.equals("sandstone") || id.equals("smooth_sandstone")
                || id.equals("cut_sandstone") || id.equals("chiseled_sandstone")) {
            return MermaPaleta.SANDSTONE;
        }
        if (id.equals("gravel") || id.equals("clay")) {
            return MermaPaleta.GRAVEL;
        }
        if (id.equals("coarse_dirt")) {
            return MermaPaleta.COARSE_DIRT;
        }
        if (id.equals("podzol")) {
            return MermaPaleta.PODZOL;
        }
        if (id.equals("mycelium")) {
            return MermaPaleta.MYCELIUM;
        }
        if (id.equals("dirt") || id.equals("rooted_dirt") || id.equals("dirt_path")
                || id.equals("farmland")) {
            return MermaPaleta.DIRT;
        }
        if (id.equals("calcite")) {
            return MermaPaleta.CALCITE;
        }
        if (id.equals("ice")) {
            return MermaPaleta.ICE;
        }
        if (id.equals("packed_ice") || id.equals("blue_ice")) {
            return MermaPaleta.PACKED_ICE;
        }
        if (id.equals("mud") || id.equals("muddy_mangrove_roots")) {
            return MermaPaleta.MUD;
        }
        if (id.equals("orange_terracotta")) {
            return MermaPaleta.ORANGE_TERRACOTTA;
        }
        if (id.equals("white_terracotta")) {
            return MermaPaleta.WHITE_TERRACOTTA;
        }
        if (id.equals("yellow_terracotta")) {
            return MermaPaleta.YELLOW_TERRACOTTA;
        }
        if (id.equals("brown_terracotta")) {
            return MermaPaleta.BROWN_TERRACOTTA;
        }
        if (id.equals("red_terracotta")) {
            return MermaPaleta.RED_TERRACOTTA;
        }
        if (id.equals("terracotta")) {
            return MermaPaleta.TERRACOTTA;
        }
        if (id.contains("planks") || id.contains("wooden")) {
            return MermaPaleta.MADERA;
        }
        if (id.endsWith("_wool") || id.equals("smooth_quartz")) {
            return MermaPaleta.SNOW;
        }
        return MermaPaleta.STONE;
    }
}
