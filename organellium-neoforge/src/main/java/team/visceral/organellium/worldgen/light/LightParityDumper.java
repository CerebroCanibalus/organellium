// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.lighting.LightEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * [DELTA] LUX-0 - harness de PARIDAD de luz: hash de los DataLayers (sky+block) de la
 * region pregen, OFF vs ON mismo seed -> identidad bit-a-bit.
 *
 * <p><b>Por que es la base</b> (decision General 2026-10-08: "primero las bases"):
 * todo ataque al motor (LUX-1 sky columnar, LUX-2 block+WLP, LUX-3 curva/colores) y la
 * CONFLUENCIA de flags como {@code batchSplit} (cambiar la intercalacion BFS/tareas no
 * debe cambiar la luz final) necesitan un gate que diga "misma luz" sin leer millones de
 * nibbles a ojo. Este vertido es ese gate.</p>
 *
 * <p><b>Armadura</b>: {@code -Dorganellium.light.parity=<label>} (vacio = OFF, default)
 * + {@code organellium.light.parity.out} (path; reforward en build.gradle.kts con
 * default {@code build/light-parity-<label>.txt}). Se vacia desde
 * {@code OrganelliumPregenDriver.dumpLightParity()} en la fase de salida del autopilot
 * (tras el DRAIN, con el server aun tiqueando).</p>
 *
 * <p><b>Canon</b> (anti-falsos-positivos): un DataLayer homogeneo {@code fill(v)} y uno
 * materializado con TODOS los nibbles = v producen el MISMO digest ({@code 0x20|v}) -
 * canonicos por valor, no por representacion. {@code getData()} solo se llama cuando
 * {@code data != null} (verificado via {@code isDefinitelyHomogenous()}) -> el dump
 * NUNCA materializa layeres (cero side-effect en vanilla; medido: un DataLayer()
 * homogeneo sigue {@code isEmpty()} tras el digest). Secciones sin objeto = 0x00.</p>
 *
 * <p><b>Conjunto de chunks</b>: el pregen con {@code purge} descarga atras del frente ->
 * el set cargado puede tener JITTER de timing entre corridas. Por eso: el vertido barre
 * el CUADRADO COMPLETO (marcando 'U' los no-cargados) y el comparador evalua solo la
 * INTERSECCION, reportando los solo-A/solo-B como WARN (no como fallo).</p>
 */
public final class LightParityDumper {

    /** Label (gate): vacio = OFF. */
    public static final String FLAG = "organellium.light.parity";
    /** Path de salida; si no esta seteado se usa {@code light-parity-<label>.txt} en el CWD. */
    public static final String OUT_FLAG = "organellium.light.parity.out";
    /**
     * Chunks con vertido de celdas crudas (sky, hex 4096 chars/seccion) para diagnostico
     * de atractores (B0 de LUX-1.2b): pares "x,z" separados por PUNTO Y COMA, p.ej.
     * "-1,-5;-9,-2;-6,6". Solo afecta al vertido (NO al criterio de estabilidad ni al
     * digest global).
     */
    public static final String DETAIL_FLAG = "organellium.light.parity.detail";
    public static final String VERSION = "v1";

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/LightParity");
    private static final long SETTLE_TIMEOUT_MS = 25_000L;

    private LightParityDumper() {
    }

    public static String label() {
        String v = System.getProperty(FLAG, "");
        return v == null ? "" : v.trim();
    }

    public static boolean isEnabled() {
        return !label().isEmpty();
    }

    /**
     * Vuelca la paridad de la region pregen. Llamar DESPUES del drain (el hilo de luz
     * puede seguir trabajando mientras el server tiquea: primero se espera quiescencia).
     */
    public static void dump(ServerLevel level, int radius) {
        if (!isEnabled() || level == null || radius <= 0) {
            return;
        }
        try {
            String body = awaitStableBody(level, radius);
            String detail = buildDetail(level);
            Path out = Path.of(System.getProperty(OUT_FLAG,
                    "light-parity-" + label() + ".txt"));
            if (out.getParent() != null) {
                Files.createDirectories(out.getParent());
            }
            String header = "# organellium light-parity " + VERSION + " label=" + label()
                    + " radius=" + radius + " seed-based-scan=square\n";
            String global = globalDigest(header + body);
            Files.writeString(out, header + body + detail + global, StandardCharsets.US_ASCII);
            LOGGER.info("[LightParity] escrito: {} ({}{})", out.toAbsolutePath(),
                    body.lines().filter(l -> !l.startsWith("#")).count() + " lineas",
                    detail.isEmpty() ? "" : " +detalle celdas");
            // D1 del plan D (ADR 0013): diff canonica SkyCanonical vs flood
            // guardado, dentro del mismo punto post-DRAIN (su propio flag).
            LightRepairProbe.run(level, label());
        } catch (Exception e) {
            LOGGER.warn("[LightParity] dump fallo: {}", e.toString(), e);
        }
    }

    /**
     * Vertido crudo sky de los chunks en {@link #DETAIL_FLAG} (secciones top-down,
     * hex de los 2048 bytes del DataLayer) - para ver EN CELDAS la divergencia de los
     * atractores (B0 de LUX-1.2b: que celdas y en que direccion difiere el anillo).
     * Se lee DESPUES del settle (fuera del criterio de estabilidad sky-only) y NO
     * entra al digest global (solo diagnostico).
     */
    private static String buildDetail(ServerLevel level) {
        String spec = System.getProperty(DETAIL_FLAG, "");
        if (spec == null || spec.isBlank()) {
            return "";
        }
        var engine = level.getChunkSource().getLightEngine();
        StringBuilder sb = new StringBuilder();
        for (String tok : spec.split(";")) {
            String[] parts = tok.trim().split(",");
            if (parts.length != 2) {
                continue;
            }
            int x;
            int z;
            try {
                x = Integer.parseInt(parts[0].trim());
                z = Integer.parseInt(parts[1].trim());
            } catch (NumberFormatException e) {
                continue;
            }
            ChunkAccess chunk = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
            sb.append("# detail chunk ").append(x).append(',').append(z);
            if (chunk == null) {
                sb.append(" NO-CARGADO\n");
                continue;
            }
            sb.append('\n');
            for (int i = 0; i < chunk.getSectionsCount(); i++) {
                int sectionY = level.getSectionYFromSectionIndex(i);
                DataLayer dl = engine.skyEngine.getDataLayerData(
                        SectionPos.of(x, sectionY, z));
                sb.append("# section ").append(sectionY).append('\n');
                if (dl == null) {
                    sb.append("S null\n");
                } else if (dl.isDefinitelyHomogenous()) {
                    int v = 0;
                    for (int cand = 0; cand <= 15; cand++) {
                        if (dl.isDefinitelyFilledWith(cand)) {
                            v = cand;
                            break;
                        }
                    }
                    sb.append("S fill ").append(v).append('\n');
                } else {
                    sb.append("S ").append(hex16(dl.getData())).append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static String hex16(byte[] raw) {
        StringBuilder sb = new StringBuilder(raw.length * 2);
        for (byte b : raw) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * Settle DOBLE (leccion del primer vertido 2026-10-08: solo hasLightWork() dio
     * falso-estable y el cielo diffirio en 151 chunks): (1) esperar quiescencia de los
     * engines y (2) exigir DOS lecturas del cuerpo IGUALES con 2s de gap (mata batches
     * en vuelo del sorter y recomputas de purge todavia convergiendo). Si no estabiliza
     * en el timeout se escribe la ultima lectura con WARN (2026-10-08: el smoke de
     * skySpread tardo >15s en estabilizar - vigilar en el A/B formal si pasa SOLO en
     * el lado tratado = bug; en ambos = recompute post-DRAIN del substrato).
     */
    private static String awaitStableBody(ServerLevel level, int radius)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + SETTLE_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline && hasLightWork(level)) {
            Thread.sleep(50L);
        }
        String body = buildBody(level, radius);
        int equalStreak = 0;
        String lastDiffSample = "(sin muestra)";
        long lastDiffCount = -1;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(2000L);
            String again = buildBody(level, radius);
            // El criterio es SKY-ONLY (leccion del difdiag 2026-10-08: en shams puras el
            // sky SI converge pero el BLOCK del anillo cliente churning ~10 chunks
            // post-DRAIN - vanilla, ambos lados - hacia que full-body NUNCA convergiera
            // y el WARN chillara siempre). El vertido se escribe COMPLETO.
            String a = skyProjection(body);
            String b = skyProjection(again);
            if (b.equals(a)) {
                equalStreak++;
                if (equalStreak >= 1) {
                    return again;
                }
            } else {
                equalStreak = 0;
                lastDiffCount = diffCount(a, b);
                lastDiffSample = firstDiffSample(a, b);
                body = again;
            }
        }
        LOGGER.warn("[LightParity] SKY INESTABLE tras {}ms: {} lineas sky distintas en "
                + "la ultima lectura. Muestra: {}", SETTLE_TIMEOUT_MS, lastDiffCount, lastDiffSample);
        return body;
    }

    /** Proyeccion sky-only: "x,z=sky=HEX,block=HEX" -> "x,z=sky=HEX" (lineas # intactas). */
    private static String skyProjection(String body) {
        StringBuilder sb = new StringBuilder(body.length());
        for (String line : body.split("\n", -1)) {
            int idx = line.indexOf(",block=");
            sb.append(idx >= 0 ? line.substring(0, idx) : line).append('\n');
        }
        return sb.toString();
    }

    /** Cuenta de lineas con valor distinto entre dos cuerpos (incluye header #). */
    private static long diffCount(String a, String b) {
        String[] la = a.split("\n");
        String[] lb = b.split("\n");
        int n = Math.min(la.length, lb.length);
        long diff = Math.abs(la.length - lb.length);
        for (int i = 0; i < n; i++) {
            if (!la[i].equals(lb[i])) {
                diff++;
            }
        }
        return diff;
    }

    /** Primeras 3 lineas distintas (clave=valor truncado a 120 chars) para el WARN. */
    private static String firstDiffSample(String a, String b) {
        String[] la = a.split("\n");
        String[] lb = b.split("\n");
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        int n = Math.min(la.length, lb.length);
        for (int i = 0; i < n && shown < 3; i++) {
            if (!la[i].equals(lb[i])) {
                if (shown > 0) {
                    sb.append(" | ");
                }
                sb.append("A[").append(trunc(la[i])).append("] vs B[").append(trunc(lb[i])).append(']');
                shown++;
            }
        }
        if (shown == 0 && la.length != lb.length) {
            sb.append("longitudes ").append(la.length).append(" vs ").append(lb.length);
        }
        return sb.toString();
    }

    private static String trunc(String s) {
        String t = s.trim();
        return t.length() > 120 ? t.substring(0, 120) + "..." : t;
    }

    private static boolean hasLightWork(ServerLevel level) {
        var engine = level.getChunkSource().getLightEngine();
        return engine.skyEngine.hasLightWork() || engine.blockEngine.hasLightWork();
    }

    private static String buildBody(ServerLevel level, int radius) {
        var engine = level.getChunkSource().getLightEngine();
        TreeMap<String, String> rows = new TreeMap<>();
        int withData = 0;
        int unloaded = 0;
        for (int x = -radius; x <= radius; x++) {
            for (int z = -radius; z <= radius; z++) {
                ChunkAccess chunk = level.getChunkSource()
                        .getChunk(x, z, ChunkStatus.FULL, false);
                String key = x + "," + z;
                if (chunk == null) {
                    rows.put(key, "U");
                    unloaded++;
                    continue;
                }
                int sky = columnDigest(engine.skyEngine, level, chunk);
                int blk = columnDigest(engine.blockEngine, level, chunk);
                rows.put(key, "sky=" + hex8(sky) + ",block=" + hex8(blk));
                withData++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# chunks=").append(rows.size())
                .append(" data=").append(withData)
                .append(" unloaded=").append(unloaded).append('\n');
        rows.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        return sb.toString();
    }

    /** CRC32 de todas las secciones de un motor para un chunk (orden: seccion ascendente). */
    static int columnDigest(LightEngine<?, ?> engine, ServerLevel level, ChunkAccess chunk) {
        CRC32 crc = new CRC32();
        var pos = chunk.getPos();
        for (int i = 0; i < chunk.getSectionsCount(); i++) {
            int sectionY = level.getSectionYFromSectionIndex(i);
            updateDigest(crc, engine.getDataLayerData(
                    SectionPos.of(pos.x, sectionY, pos.z)));
        }
        return (int) crc.getValue();
    }

    /**
     * Canon del digest de UNA seccion (pure, testeable):
     * 0x00 = sin DataLayer; 0x20|v = homogeneo con valor v (OBJETO o materializado
     * uniforme - canonico); 0x03 + 2048 bytes = contenido mixto.
     * NUNCA materializa: getData() solo con data != null (tras isDefinitelyHomogenous).
     */
    static void updateDigest(CRC32 crc, DataLayer dl) {
        if (dl == null) {
            crc.update(0x00);
            return;
        }
        if (dl.isDefinitelyHomogenous()) {
            for (int v = 0; v <= 15; v++) {
                if (dl.isDefinitelyFilledWith(v)) {
                    crc.update(0x20 | v);
                    return;
                }
            }
            crc.update(0x2F); // inalcanzable: defaultValue es 0..15
            return;
        }
        // data != null aqui (isDefinitelyHomogenous() == data==null) -> sin mutacion.
        byte[] raw = dl.getData();
        Integer uniform = uniformValue(raw);
        if (uniform != null) {
            crc.update(0x20 | uniform);
            return;
        }
        crc.update(0x03);
        crc.update(raw, 0, raw.length);
    }

    /** v si TODOS los nibbles del array son v; null si hay mezcla. */
    private static Integer uniformValue(byte[] raw) {
        if (raw.length == 0) {
            return null;
        }
        int v = raw[0] & 15;
        byte expected = (byte) (v * 0x11); // ambos nibbles = v
        for (byte b : raw) {
            if (b != expected) {
                return null;
            }
        }
        return v;
    }

    private static String globalDigest(String body) {
        CRC32 crc = new CRC32();
        byte[] bytes = body.getBytes(StandardCharsets.US_ASCII);
        crc.update(bytes, 0, bytes.length);
        return "# global=" + hex8((int) crc.getValue()) + "\n";
    }

    private static String hex8(int v) {
        return String.format(Locale.ROOT, "%08x", v);
    }
}
