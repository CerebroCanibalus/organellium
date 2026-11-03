// [DELTA] Organellium (2026-10-27) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.system.MemoryUtil;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import team.visceral.organellium.support.TestBootstrap;
import team.visceral.organellium.worldgen.clima.OrganelliumRejillaClima;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuAsyncLane;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuBiomas;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-27) M3.5a: gate de la PRIMITIVA ASINCRONA (`OrganelliumGpuAsyncLane`) y del
 * `seleccionarAsync` del organo de biomas.
 *
 * <p>Lo que exige la casa antes de confiar en un mecanismo nuevo:
 * <ol>
 *   <li><b>exactitud</b>: el readback async entrega los mismos bytes que el sincronico;</li>
 *   <li><b>no-espera</b>: el submit vuelve sin `clFinish` (se comprueba con un lote grande y
 *       meditando el tiempo del enqueue contra el de la espera), y la conversion corre en otro
 *       hilo (el del driver), no en el Test worker;</li>
 *   <li><b>anti-GC y sin fugas</b>: 200 requests concurrentes, todos correctos, `pendientes()`
 *       vuelve a 0 y `completados == encolados` (el contrato de retencion del container);</li>
 *   <li><b>paridad con el sync</b>: `seleccionarAsync` == `seleccionar` en el mismo q6 (misma
 *       tabla, mismo kernel) - el async no puede cambiar NI UN indice, es la misma cola in-order
 *       sin la espera del ultimo.</li>
 * </ol>
 */
class GpuAsyncLaneTest {

    static {
        System.setProperty("organellium.coral.enabled", "true");
        System.setProperty("organellium.coral.biomas", "true");
    }

    private static long subir(OrganelliumGpuDevice dev, ByteBuffer datos) {
        IntBuffer err = org.lwjgl.BufferUtils.createIntBuffer(1);
        return CL10.clCreateBuffer(dev.context(),
                (long) CL10.CL_MEM_READ_ONLY | (long) CL10.CL_MEM_COPY_HOST_PTR, datos, err);
    }

    /** Crea un patron de n shorts determinista. */
    private static ByteBuffer patron(int n, long seed) {
        ByteBuffer b = MemoryUtil.memAlloc(n * 2);
        java.nio.ShortBuffer sb = b.asShortBuffer();
        Random r = new Random(seed);
        for (int i = 0; i < n; i++) {
            sb.put(i, (short) r.nextInt(65536));
        }
        return b;
    }

    @Test
    void readbackAsyncEsExactoYAsincrono() throws Exception {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lane");
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        final int n = 512 * 1024;                       // 1 MB: la copia tarda medible
        ByteBuffer src = patron(n, 777L);
        int[] esperado = new int[n];
        java.nio.ShortBuffer sbv = src.asShortBuffer();
        for (int i = 0; i < n; i++) {
            esperado[i] = sbv.get(i) & 0xFFFF;
        }
        long buf = subir(dev, src);
        assertTrue(buf != 0, "el upload del patron fallo");
        try {
            long t0 = System.nanoTime();
            CompletableFuture<int[]> raw = OrganelliumGpuAsyncLane.readbackShortsAsync(
                    dev.queue(), buf, n);
            long tSubmit = System.nanoTime() - t0;
            // [DELTA] (2026-11-03) LANDMINE 60 EN UNA PUERTA: `thenApply` sobre un future YA
            // completado corre en el hilo que lo adjunta (el Test worker), no en el del driver.
            // Con el kernel del tablero 19x mas rapido, la copia de 1 MB termina antes de que se
            // adjunte la continuacion y la puerta se ponia roja por construccion (pasaba sola y
            // fallaba en la suite). Lo que el lane PROMETE es: submit que no bloquea, valores
            // exactos y cero pendientes; el hilo de la continuacion solo se puede exigir si la
            // continuacion llego ANTES que la copia. (x_x)
            boolean yaHecho = raw.isDone();
            AtomicReference<String> hilo = new AtomicReference<>();
            int[] out = raw.thenApply(r -> {
                hilo.set(Thread.currentThread().getName());
                return r;
            }).get(90, TimeUnit.SECONDS);
            assertEquals(n, out.length, "tamano del readback");
            for (int i = 0; i < n; i++) {
                if (out[i] != esperado[i]) {
                    org.junit.jupiter.api.Assertions.fail("diff en " + i + ": " + out[i]
                            + " vs " + esperado[i]);
                }
            }
            long tTotalNs = System.nanoTime() - t0;
            System.out.printf("=== AsyncLane | n=%d submit=%d ms total=%d ms hilo-callback=%s | %s%n",
                    n, tSubmit / 1_000_000L, tTotalNs / 1_000_000L, hilo.get(),
                    OrganelliumGpuAsyncLane.resumen());
            // El submit NO bloquea: volver en <100 ms con 1 MB pendiente de copiar es el
            // contrato; si alguien metiera un clFinish aqui, esta marca se dispara.
            assertTrue(tSubmit < 100_000_000L,
                    "el submit bloqueo " + (tSubmit / 1_000_000L) + " ms (⊘ clFinish en la via)");
            // La conversion corrio en el hilo del driver, no en el Test worker.
            assertNotNull(hilo.get(), "nadie completo el future inline?");
            if (yaHecho) {
                // [DELTA] (2026-11-03) La copia gano la carrera: la continuacion corre donde se
                // adjunta. NO es un fallo del lane (landmine 60). (o_-)
                System.out.println("[aviso] readback ya completo al adjuntar la continuacion"
                        + " (landmine 60): no se exige el hilo");
            } else {
                assertTrue(!"Test worker".equals(hilo.get()),
                        "el callback se completo en el hilo del test: " + hilo.get());
            }
            assertEquals(0, OrganelliumGpuAsyncLane.pendientes(),
                    "el request dejo pending colgado: " + OrganelliumGpuAsyncLane.resumen());
        } finally {
            MemoryUtil.memFree(src);
        }
    }

    @Test
    void doscientosRequestsConcurrentesSinFugas() throws Exception {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lane");
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        List<long[]> bufs = new ArrayList<>();
        List<CompletableFuture<int[]>> futs = new ArrayList<>();
        List<int[]> esperados = new ArrayList<>();
        for (int t = 0; t < 200; t++) {
            int n = 16 + (t % 17) * 64;
            ByteBuffer src = patron(n, 1000L + t);
            java.nio.ShortBuffer sbv = src.asShortBuffer();
            int[] esp = new int[n];
            for (int i = 0; i < n; i++) {
                esp[i] = sbv.get(i) & 0xFFFF;
            }
            long buf = subir(dev, src);
            assertTrue(buf != 0, "upload t=" + t);
            int[] outEsperado = esp;
            CompletableFuture<int[]> f = OrganelliumGpuAsyncLane.readbackShortsAsync(
                            dev.queue(), buf, n, false, buf, 0L)  // el lane libera buf en el callback
                    .thenApply(r -> {
                        assertEquals(outEsperado.length, r.length);
                        for (int i = 0; i < r.length; i++) {
                            assertEquals(outEsperado[i], r[i], "diff en t=" + i);
                        }
                        return r;
                    });
            futs.add(f);
            esperados.add(esp);
            MemoryUtil.memFree(src);   // COPY_HOST_PTR ya copio en la creacion
        }
        int ok = 0;
        for (CompletableFuture<int[]> f : futs) {
            f.get(90, TimeUnit.SECONDS);
            ok++;
        }
        assertEquals(200, ok);
        // Drenar: los pendientes del lane se liberan en el callback; aqui deben ser 0.
        Thread.sleep(50);
        assertEquals(0, OrganelliumGpuAsyncLane.pendientes(),
                "fuga de pending: " + OrganelliumGpuAsyncLane.resumen());
        System.out.println("=== AsyncLane stress200 | " + OrganelliumGpuAsyncLane.resumen());
    }

    @Test
    void seleccionarAsyncIgualaAlSincronico() throws Exception {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lane");
        TestBootstrap.vanilla();
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        Climate.ParameterList<ResourceKey<Biome>> pl =
                MultiNoiseBiomeSourceParameterList.knownPresets()
                        .get(MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD);
        OrganelliumRejillaClima<?> tabla = OrganelliumRejillaClima.desde(pl);
        final int n = 4096;
        int[] q6 = new int[n * 6];
        Random r = new Random(31337L);
        for (int i = 0; i < n * 6; i++) {
            q6[i] = r.nextInt(20001) - 10000;
        }
        int[] sync = OrganelliumGpuBiomas.seleccionar(dev, tabla, q6, n);
        assertNotNull(sync, "el sync fallo (no deberia: mismo kernel que BiomasGpuParityTest)");
        CompletableFuture<int[]> fut = OrganelliumGpuBiomas.seleccionarAsync(dev, tabla, q6, n);
        assertNotNull(fut, "seleccionarAsync devolvio null");
        int[] out = fut.get(60, TimeUnit.SECONDS);
        int diffs = 0;
        for (int i = 0; i < n; i++) {
            if (out[i] != sync[i]) {
                diffs++;
            }
        }
        System.out.println("=== AsyncLane seleccion | n=" + n + " diffs=" + diffs + " | "
                + OrganelliumGpuAsyncLane.resumen());
        assertEquals(0, diffs, "el async NO es exacto contra el sincronico (mismo kernel/cola)");
    }
}
