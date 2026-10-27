// [DELTA] Organellium (2026-10-11) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.phys.shapes.Shapes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.engine.light.LightLevels;
import team.visceral.organellium.engine.light.SkyCanonical;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * D1 del plan D (ADR 0013): diff de la respuesta CANONICA ({@link SkyCanonical})
 * contra el flood vanilla GUARDADO, sobre datos reales del mundo - la magnitud y
 * la localizacion de la reparacion ANTES de construir la lamina D2.
 *
 * <p>Corre al final de {@link LightParityDumper.dump()} (punto post-DRAIN, server
 * tiqueando). REQUIERE (los tres reforward en build.gradle.kts):
 * {@code organellium.lux.repairProbe=true} + {@code organellium.light.parity}
 * activo (es el invocador) + {@code organellium.light.parity.detail} con los
 * chunks a reparar. Flag acoplado: sin detail se WARN y no corre (leccion b1).</p>
 *
 * <p>Por region (chunk detalle + halo de 2 = 5x5 chunks, altura completa del
 * mundo): carga opacity/stored-sky/pisos-de-fuentes REALES, corre
 * {@link SkyCanonical#compute} (region cerrada) y evalua SOLO el chunk centro
 * (el halo amortigua la luz que entra desde fuera de la region). Reporta:</p>
 * <ul>
 *   <li>subidas (canonico &gt; guardado = flood incompleto: el shortfall del
 *       wobble),</li>
 *   <li>bajas (canonico &lt; guardado = sobrante: decrease estancado o luz
 *       entrante de FUERA de la region que el halo no cubrio),</li>
 *   <li>histograma y (64-79 = la banda B0 del wobble),</li>
 *   <li>delta-halo y anillo (artefacto de frontera: si dominan, agrandar halo).</li>
 * </ul>
 *
 * <p>Stored = {@code skyEngine.getLightValue(pos)} (verdad SEMANTICA del juego:
 * secciones sin DataLayer devuelven 15 via walk-up/top-section, ver
 * {@code SkyLightSectionStorage.getLightValue} - NUNCA 0; el vertido crudo del
 * dumper usa la vista de DataLayers y es otra cosa). Occlusion = par de caras
 * vanilla via {@code LightEngine.getOcclusionShape} + {@code Shapes}.</p>
 *
 * <p>Thread: el mismo del dumper (hilo de salida del autopilot); mutables
 * compartidos = un solo hilo.</p>
 */
public final class LightRepairProbe {

    public static final String FLAG = "organellium.lux.repairProbe";
    private static final int HALO_CHUNKS = 2;
    private static final int MAX_HALO_LIST = 20000;
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/LightRepair");
    private static final Direction[] DIRS = Direction.values();
    private static final BlockPos.MutableBlockPos POS_A = new BlockPos.MutableBlockPos();
    private static final BlockPos.MutableBlockPos POS_B = new BlockPos.MutableBlockPos();

    private LightRepairProbe() {
    }

    public static void run(ServerLevel level, String parityLabel) {
        if (level == null || !Boolean.getBoolean(FLAG)) {
            return;
        }
        String spec = System.getProperty(LightParityDumper.DETAIL_FLAG, "");
        if (spec == null || spec.isBlank()) {
            LOGGER.warn("[LuxRepair] ACTIVO pero {} vacio -> nada que reparar "
                    + "(flag acoplado: repairProbe REQUIERE detail)",
                    LightParityDumper.DETAIL_FLAG);
            return;
        }
        try {
            List<int[]> detail = parseDetail(spec);
            if (detail.isEmpty()) {
                LOGGER.warn("[LuxRepair] {} sin chunks validos", LightParityDumper.DETAIL_FLAG);
                return;
            }
            StringBuilder out = new StringBuilder();
            out.append("# organellium light-repair D1 label=").append(parityLabel)
                    .append(" halo=").append(HALO_CHUNKS).append('\n');
            long t0 = System.currentTimeMillis();
            // acc: 0=delta centro, 1=subio, 2=bajo, 3=maxSube, 4=maxBaja, 5=delta halo
            long[] acc = new long[6];
            for (int[] c : detail) {
                appendRegion(level, c[0], c[1], out, acc);
            }
            // Pasada 2 (+8s): si el delta-centro o el CRC del centro CAMBIAN, la
            // luz seguia moviendose post-settle = el wobble es TRANSITORIO (fase
            // de una convergencia lenta), no un atractor estable.
            out.append("# pasada2 +8s\n");
            Thread.sleep(8000L);
            long[] acc2 = new long[6];
            StringBuilder out2 = new StringBuilder();
            for (int[] c : detail) {
                appendRegion(level, c[0], c[1], out2, acc2);
            }
            out.append(out2);
            LOGGER.info("[LuxRepair] timeline: t0 centro-delta={} halo={} | "
                            + "t8 centro-delta={} halo={}",
                    acc[0], acc[5], acc2[0], acc2[5]);
            // El vertido de paridad es el artefacto hermano: el repair se escribe
            // en el MISMO directorio (el OUT del parity puede ser absoluto).
            String outFlag = System.getProperty(LightParityDumper.OUT_FLAG, "");
            String name = "light-repair-" + (parityLabel.isEmpty() ? "x" : parityLabel) + ".txt";
            Path p;
            if (outFlag != null && !outFlag.isBlank() && Path.of(outFlag).getParent() != null) {
                p = Path.of(outFlag).getParent().resolve(name);
            } else {
                p = Path.of("build", name);
            }
            if (p.getParent() != null) {
                Files.createDirectories(p.getParent());
            }
            Files.writeString(p, out, StandardCharsets.US_ASCII);
            LOGGER.info("[LuxRepair] escrito: {} | centro delta={} (subio={} bajo={}"
                            + " maxSube={} maxBaja={}) | halo delta={} | {}ms",
                    p.toAbsolutePath(), acc[0], acc[1], acc[2], acc[3], acc[4], acc[5],
                    System.currentTimeMillis() - t0);
        } catch (Exception e) {
            LOGGER.warn("[LuxRepair] fallo: {}", e.toString(), e);
        }
    }

    private static List<int[]> parseDetail(String spec) {
        List<int[]> out = new ArrayList<>();
        for (String tok : spec.split(";")) {
            String[] parts = tok.trim().split(",");
            if (parts.length != 2) {
                continue;
            }
            try {
                out.add(new int[]{Integer.parseInt(parts[0].trim()),
                        Integer.parseInt(parts[1].trim())});
            } catch (NumberFormatException e) {
                // token malformado: se ignora (mismo criterio que buildDetail)
            }
        }
        return out;
    }

    private static void appendRegion(ServerLevel level, int dcx, int dcz,
            StringBuilder out, long[] acc) {
        int x0 = (dcx - HALO_CHUNKS) * 16;
        int z0 = (dcz - HALO_CHUNKS) * 16;
        int x1 = (dcx + HALO_CHUNKS) * 16 + 15;
        int z1 = (dcz + HALO_CHUNKS) * 16 + 15;
        int y0 = level.getMinBuildHeight();
        int y1 = y0 + level.getHeight() - 1;
        int sx = x1 - x0 + 1;
        int sy = y1 - y0 + 1;
        int sz = z1 - z0 + 1;
        long cellsLong = (long) sx * sy * sz;
        if (cellsLong > Integer.MAX_VALUE) {
            LOGGER.warn("[LuxRepair] region {}x{}x{} demasiado grande -> saltada",
                    sx, sy, sz);
            return;
        }
        int cells = (int) cellsLong;

        // Region cerrada: los (2*halo+1)^2 chunks deben existir.
        int span = 2 * HALO_CHUNKS + 1;
        ChunkAccess[] chunks = new ChunkAccess[span * span];
        for (int icx = 0; icx < span; icx++) {
            for (int icz = 0; icz < span; icz++) {
                int cx = dcx - HALO_CHUNKS + icx;
                int cz = dcz - HALO_CHUNKS + icz;
                ChunkAccess chunk = level.getChunkSource()
                        .getChunk(cx, cz, ChunkStatus.FULL, false);
                if (chunk == null) {
                    LOGGER.warn("[LuxRepair] region incompleta (chunk ausente {},{}) "
                            + "-> detalle {},{} saltado", cx, cz, dcx, dcz);
                    return;
                }
                chunks[icx * span + icz] = chunk;
            }
        }

        int[] lowest = new int[sx * sz];
        int[] lb = new int[cells];
        BlockState[] states = new BlockState[cells];
        var engine = level.getChunkSource().getLightEngine();
        BlockState air = Blocks.AIR.defaultBlockState();

        for (int icx = 0; icx < span; icx++) {
            for (int icz = 0; icz < span; icz++) {
                ChunkAccess chunk = chunks[icx * span + icz];
                int cx = dcx - HALO_CHUNKS + icx;
                int cz = dcz - HALO_CHUNKS + icz;
                int ix0 = cx * 16 - x0;
                int iz0 = cz * 16 - z0;
                ChunkSkyLightSources sources = chunk.getSkyLightSources();
                for (int rx = 0; rx < 16; rx++) {
                    for (int rz = 0; rz < 16; rz++) {
                        lowest[ix0 + rx + (iz0 + rz) * sx] = sources.getLowestSourceY(rx, rz);
                    }
                }
                for (int i = 0; i < chunk.getSectionsCount(); i++) {
                    int sectionY = level.getSectionYFromSectionIndex(i);
                    int baseY = sectionY * 16;
                    if (baseY + 15 < y0 || baseY > y1) {
                        continue;
                    }
                    LevelChunkSection sec = chunk.getSections()[i];
                    boolean airOnly = sec.hasOnlyAir();
                    for (int ry = 0; ry < 16; ry++) {
                        int y = baseY + ry;
                        if (y < y0 || y > y1) {
                            continue;
                        }
                        for (int rx = 0; rx < 16; rx++) {
                            int x = cx * 16 + rx;
                            int ix = ix0 + rx;
                            for (int rz = 0; rz < 16; rz++) {
                                int z = cz * 16 + rz;
                                int idx = ((y - y0) * sz + (iz0 + rz)) * sx + ix;
                                if (airOnly) {
                                    states[idx] = air;
                                } else {
                                    BlockState st = sec.getBlockState(rx, ry, rz);
                                    states[idx] = st;
                                    POS_A.set(x, y, z);
                                    lb[idx] = st.getLightBlock(level, POS_A);
                                }
                            }
                        }
                    }
                }
            }
        }

        RegionLevels levels = new RegionLevels(x0, y0, z0, sx, sy, sz, lb);
        SkyCanonical.Occlusion occ = (ax, ay, az, bx, by, bz, dir) -> {
            int ia = ((ay - y0) * sz + (az - z0)) * sx + (ax - x0);
            int ib = ((by - y0) * sz + (bz - z0)) * sx + (bx - x0);
            return Shapes.faceShapeOccludes(
                    LightEngine.getOcclusionShape(level, POS_A.set(ax, ay, az),
                            states[ia], DIRS[dir]),
                    LightEngine.getOcclusionShape(level, POS_B.set(bx, by, bz),
                            states[ib], DIRS[dir ^ 1]));
        };
        SkyCanonical.compute(levels, occ, lowest, x0, y0, z0, x1, y1, z1);

        // Diff: SOLO el chunk centro cuenta como reparacion; halo = amortiguador.
        // Stored = getLightValue (verdad semantica del juego, no la vista cruda).
        int cx0 = dcx * 16;
        int cz0 = dcz * 16;
        long center = 0;
        long up = 0;
        long down = 0;
        long maxUp = 0;
        long maxDn = 0;
        long halo = 0;
        long haloBorde = 0;
        int haloListed = 0;
        long[] bu = new long[3];
        long[] bd = new long[3];
        StringBuilder cellLines = new StringBuilder();
        for (int y = y0; y <= y1; y++) {
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    POS_A.set(x, y, z);
                    int stored = engine.skyEngine.getLightValue(POS_A);
                    int canon = levels.sky(x, y, z);
                    if (canon == stored) {
                        continue;
                    }
                    boolean inCenter = x >= cx0 && x < cx0 + 16
                            && z >= cz0 && z < cz0 + 16;
                    if (!inCenter) {
                        halo++;
                        // Borde (1 block del borde de la region) = artefacto de la
                        // region cerrada; interno = divergencia real cerca del centro.
                        if (x <= x0 + 1 || x >= x1 - 1 || z <= z0 + 1 || z >= z1 - 1) {
                            haloBorde++;
                        }
                        if (haloListed < MAX_HALO_LIST) {
                            cellLines.append("H ").append(x).append(',').append(y)
                                    .append(',').append(z).append(' ').append(stored)
                                    .append(' ').append(canon).append('\n');
                            haloListed++;
                        }
                        continue;
                    }
                    center++;
                    int delta = canon - stored;
                    int b = y < 64 ? 0 : (y < 80 ? 1 : 2);
                    if (delta > 0) {
                        up++;
                        maxUp = Math.max(maxUp, delta);
                        bu[b]++;
                    } else {
                        down++;
                        maxDn = Math.max(maxDn, -delta);
                        bd[b]++;
                    }
                    cellLines.append(x).append(',').append(y).append(',').append(z)
                            .append(' ').append(stored).append(' ').append(canon).append('\n');
                }
            }
        }
        out.append("# detalle ").append(dcx).append(',').append(dcz)
                .append(" region x=[").append(x0).append(',').append(x1)
                .append("] y=[").append(y0).append(',').append(y1)
                .append("] z=[").append(z0).append(',').append(z1)
                .append("] celdas=").append(cells).append('\n');
        out.append("#   delta-centro=").append(center)
                .append(" subio=").append(up).append(" bajo=").append(down)
                .append(" maxSube=").append(maxUp).append(" maxBaja=").append(maxDn).append('\n');
        out.append("#   y<64 subio=").append(bu[0]).append(" bajo=").append(bd[0])
                .append(" | y64-79 subio=").append(bu[1]).append(" bajo=").append(bd[1])
                .append(" | y>=80 subio=").append(bu[2]).append(" bajo=").append(bd[2]).append('\n');
        out.append("#   delta-halo=").append(halo)
                .append(" (borde=").append(haloBorde)
                .append(" interno=").append(halo - haloBorde).append(")\n");
        ChunkAccess centerChunk = level.getChunkSource().getChunk(dcx, dcz,
                ChunkStatus.FULL, false);
        if (centerChunk != null) {
            out.append("#   crc-centro=").append(Integer.toHexString(
                    LightParityDumper.columnDigest(engine.skyEngine, level, centerChunk)))
                    .append('\n');
        }
        out.append(cellLines);

        acc[0] += center;
        acc[1] += up;
        acc[2] += down;
        acc[3] = Math.max(acc[3], maxUp);
        acc[4] = Math.max(acc[4], maxDn);
        acc[5] += halo;
        LOGGER.info("[LuxRepair] detalle {},{}: delta-centro={} (subio={} bajo={}) "
                        + "delta-halo={}", dcx, dcz, center, up, down, halo);
    }

    /** Region acotada sobre arrays planos (indices = mundo - origen). */
    private static final class RegionLevels implements LightLevels {
        private final int x0;
        private final int y0;
        private final int z0;
        private final int sx;
        private final int sy;
        private final int sz;
        private final int[] sky;
        private final int[] block;
        private final int[] lightBlock;

        RegionLevels(int x0, int y0, int z0, int sx, int sy, int sz, int[] lightBlock) {
            this.x0 = x0;
            this.y0 = y0;
            this.z0 = z0;
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            int n = sx * sy * sz;
            this.sky = new int[n];
            this.block = new int[n];
            this.lightBlock = lightBlock;
        }

        private int idx(int x, int y, int z) {
            return ((y - y0) * sz + (z - z0)) * sx + (x - x0);
        }

        @Override
        public int sky(int x, int y, int z) {
            return sky[idx(x, y, z)];
        }

        @Override
        public void setSky(int x, int y, int z, int level) {
            sky[idx(x, y, z)] = level;
        }

        @Override
        public int block(int x, int y, int z) {
            return block[idx(x, y, z)];
        }

        @Override
        public void setBlock(int x, int y, int z, int level) {
            block[idx(x, y, z)] = level;
        }

        @Override
        public int lightBlock(int x, int y, int z) {
            return lightBlock[idx(x, y, z)];
        }
    }
}
