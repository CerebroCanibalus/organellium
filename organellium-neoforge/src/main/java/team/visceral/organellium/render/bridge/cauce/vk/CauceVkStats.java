// [DELTA] (2026-10-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.vk;

import net.vulkanmod.Initializer;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * Instrumento unico de Cauce-V: una pasada por segundo desde el hilo de render y una linea por
 * capa encendida ({@code [sync]}, {@code [cauce]}, {@code [upload]}, {@code [indirect]}).
 *
 * <p>Ley L5: el instrumento nace con su bandera ({@code organellium.cauce.vk.log}) y no mide nada
 * cuando la capa esta apagada: un contador que siempre da 0 no es evidencia de nada.</p>
 */
public final class CauceVkStats {

    private static final long WINDOW_NANOS = 1_000_000_000L;

    private static final List<Supplier<String>> SOURCES = new CopyOnWriteArrayList<>();

    private static long windowStart = System.nanoTime();
    private static long frames;
    private static boolean flagsLogged;

    private CauceVkStats() {
    }

    /** Una capa registra aqui su linea. El supplier puede devolver null (nada que contar). */
    public static void register(Supplier<String> source) {
        SOURCES.add(source);
    }

    /** Se llama una vez por frame, desde {@code Renderer.preInitFrame} (hilo de render). */
    public static void tick() {
        // Ley L9: el valor efectivo de cada bandera sale en el log aunque el instrumento este
        // apagado; si no aparece, ese brazo no se puede auditar. (o_o)
        if (!flagsLogged) {
            flagsLogged = true;
            CauceVkConfig.logFlags();
        }

        if (!CauceVkConfig.LOG) {
            return;
        }

        frames++;

        long now = System.nanoTime();

        if (now - windowStart < WINDOW_NANOS) {
            return;
        }

        double seconds = (now - windowStart) * 1.0e-9d;
        int rendered = (int) Math.round(frames / seconds);

        windowStart = now;
        frames = 0L;

        for (Supplier<String> source : SOURCES) {
            try {
                String line = source.get();

                if (line != null) {
                    Initializer.LOGGER.info("{} fps_render={}", line, rendered);
                }
            } catch (Throwable t) {
                Initializer.LOGGER.warn("[cauce] fallo al emitir la linea de metricas", t);
            }
        }
    }
}