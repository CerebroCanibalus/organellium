// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.render.chunk;

import net.vulkanmod.Initializer;

/**
 * F4: la {@code SectionTable} de cada area, en VRAM.
 *
 * <p>La tabla vive en RAM y dice QUE hay y CUANTO en cada seccion (el registro es un
 * {@code VkDrawIndexedIndirectCommand} valido). Para que el cull de computo la lea sin que la CPU
 * la copie cada frame, se mantiene una copia en un SSBO y se sube SOLO cuando cambia.</p>
 *
 * <p><b>El coste es cero mientras nadie la pida</b>: el SSBO se asigna la primera vez que alguien
 * lo pide con {@code ChunkArea.sectionTableGpu()}, asi que hoy (sin consumidor) no se reserva ni un
 * byte, y manana sera la fuente de los comandos del draw indirecto. Por eso la bandera nace APAGADA
 * y los gametests la encienden: el mecanismo se prueba en el banco, no en la cara del jugador.</p>
 *
 * <p>Las cuentas de aqui existen porque sin ellas "el buffer existe" y "el buffer tiene los datos
 * correctos" se ven igual en el log. La verificacion se hace por LECTURA DE VUELTA, que es lo unico
 * que distingue una cosa de la otra.</p>
 */
public final class TableSsb {

    /** F4: mantener la tabla de cada area en un SSBO. (o_o) */
    public static final boolean ENABLED = bool("organellium.render.table", false);

    /** Cuantas subidas se verifican por lectura de vuelta (diagnostico, luego se calla). (o_o) */
    public static final int VERIFY_UPLOADS = integer("organellium.render.table.verify", 3);

    private static int uploads;
    private static int readbacks;
    private static long bytesUploaded;
    private static int verified;
    private static int mismatches;
    private static int firstMismatchOffset = -1;

    private TableSsb() {
    }

    /**
     * [DELTA] (2026-10-29) GLOBAL, no por area: la lectura de vuelta cuesta un memcpy de la tabla
     * entera (245 KB) y con un contador por area se verificaban decenas de veces en el arranque.
     * Aqui se comprueba el mecanismo las primeras N veces y despues se calla. (o_o)
     */
    public static boolean shouldVerify() {
        return readbacks < VERIFY_UPLOADS;
    }

    public static void recordUpload(int bytes) {
        uploads++;
        bytesUploaded += bytes;
    }

    public static void recordVerified(int bytes) {
        verified++;
        readbacks++;
        Initializer.LOGGER.info("[table] verificacion por lectura de vuelta: {} B, OK (subida {})",
                bytes, uploads);
    }

    /**
     * [DELTA] (2026-10-29) Un desajuste aqui NO es cosmetico: significa que el cull de F4 leeria
     * comandos que no son los que la CPU cree. Se registra el OFFSET porque el offset dice que slot
     * y que tipo estan mal, y sin eso el aviso no sirve para nada. (x_x)
     */
    public static void recordMismatch(int offset, int bytes) {
        mismatches++;
        readbacks++;

        if (firstMismatchOffset < 0) {
            firstMismatchOffset = offset;
        }

        Initializer.LOGGER.error("[table] LECTURA DE VUELTA DISTINTA en el byte {} de {} (subida {})",
                offset, bytes, uploads);
    }

    public static int uploads() {
        return uploads;
    }

    public static long bytesUploaded() {
        return bytesUploaded;
    }

    public static int verified() {
        return verified;
    }

    public static int mismatches() {
        return mismatches;
    }

    public static int firstMismatchOffset() {
        return firstMismatchOffset;
    }

    /** Linea unica para el log del test: lo que se subio y si se comprobo que llego bien. (o_o) */
    public static String describe() {
        return String.format("subidas=%d bytes=%d verificadas=%d desajustes=%d primerDesajuste=%d",
                uploads, bytesUploaded, verified, mismatches, firstMismatchOffset);
    }

    private static boolean bool(String key, boolean defaultValue) {
        String value = System.getProperty(key);

        return value == null ? defaultValue : Boolean.parseBoolean(value);
    }

    private static int integer(String key, int defaultValue) {
        String value = System.getProperty(key);

        if (value == null) {
            return defaultValue;
        }

        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            Initializer.LOGGER.warn("[table] valor invalido para {}: {} (se usa {})", key, value, defaultValue);

            return defaultValue;
        }
    }
}
