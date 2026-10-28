// [DELTA] (2026-10-28) LUZ/G1 - HOST del seeding de cielo en GPU (ADR-0022 SS2, ADR-0024).
//
// MECANICA: la misma que `CarveGpu` (landmine 19). Cola y kernel POR HILO en un ThreadLocal,
// buffers que crecen y se reusan (`dimensionar` con mapa de tamanos porque LWJGL no expone el
// tamano de un cl_mem), contadores, y fallback a CPU devolviendo null ante CUALQUIER fallo (build,
// buffer, despacho, readback). Nunca hay luz a medias: o se devuelve la seccion entera o null. (o_o)
//
// CONTRATO CON EL LLAMADOR. La salida NO son posiciones: es, por seccion, el DataLayer YA sembrado
// (2048 B) mas un byte de banderas por celda. Los 5 booleanos viajan crudos y el `entry` de la FIFO
// se construye con la API de VANILLA (`entrada(int)`, que delega en
// `LightEngine.QueueEntry.increaseSkySourceInDirections`): el bit-packing no se reimplementa en
// ningun sitio, y un test fija las 32 combinaciones contra vanilla. Duplicar esos bits en el kernel
// seria el bug de paridad perfecto. (^o^)
//
// COSTE QUE HAY QUE MEDIR (no medido aqui): el despacho + `clFinish` se paga UNA vez por lote y hoy
// el mixin llama con lote = 1 chunk. El lote existe en la API (`sembrar(Entrada[])`) para cuando la
// mailbox de luz pueda agrupar; con lote 1 esta GPU puede ser NEUTRA O PEOR que la CPU y por eso la
// bandera nace OFF (ADR-0022 SS3: el coste fijo del despacho mata las fases de una unidad). (x_x)
package team.visceral.organellium.worldgen.light;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.BufferUtils;
import org.lwjgl.PointerBuffer;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.lwjgl.opencl.CL10.*;
import static org.lwjgl.system.MemoryUtil.memCallocPointer;
import static org.lwjgl.system.MemoryUtil.memFree;

public final class LuzSeedingGpu {

    /** Interruptor del organo (OFF por defecto: nace apagado, regla de la casa). (o_-) */
    public static final String FLAG = "organellium.gpu.luz.seeding";
    /** Sonda de tramos (subida / kernel / bajada). NO usar en un A/B de tasa (L5). (o_-) */
    public static final String FLAG_SONDA = "organellium.gpu.luz.seeding.probe";

    private static final String KERNEL = "/assets/organellium/gpu/light.cl";

    /** Celdas por seccion de luz. (o_-) */
    public static final int CELDAS = 256;
    /** Bytes del DataLayer de una seccion (16x16x16 nibbles). (o_-) */
    public static final int BYTES_SECCION = 2048;
    /**
     * Bytes de banderas por seccion: un byte por CELDA (4096), no por byte de nibble. Mezclar los
     * dos tamanios es un desbordamiento silencioso de 2x (se pago una vez en el gate). (x_x)
     */
    public static final int BYTES_BANDERAS_SECCION = 4096;
    /** Flujo de alturas por chunk: [self][z-][z+][x-][x+], 256 ints cada uno. (o_-) */
    public static final int FUENTES_POR_CHUNK = 5 * CELDAS;
    /** Work-items por seccion (un byte de DataLayer cada uno). (o_-) */
    public static final int ITEMS_SECCION = 128;

    /** Tope de secciones por chunk en un lote (384 de altura / 16 = 24; 64 deja aire). (o_-) */
    private static final int SECCIONES_MAX = 64;
    /** Tope de chunks por lote: 64 * 64 * 2048 B = 8 MB por buffer. (o_-) */
    public static final int LOTE_MAX = 64;

    public static final AtomicLong LOTES = new AtomicLong();
    public static final AtomicLong CHUNKS = new AtomicLong();
    public static final AtomicLong CAIDAS = new AtomicLong();

    private static final org.apache.logging.log4j.Logger LOGGER =
            org.apache.logging.log4j.LogManager.getLogger("Organellium/LightStats");

    /** Sonda gateada: nanos por tramo (solo se acumulan con `FLAG_SONDA` ON). (o_-) */
    private static final AtomicLong NS_SUBIDA = new AtomicLong();
    private static final AtomicLong NS_KERNEL = new AtomicLong();
    private static final AtomicLong NS_BAJADA = new AtomicLong();

    private static volatile long programa;
    private static volatile boolean roto;

    /** Recursos POR HILO: cola, kernel, cl_mem y staging. (landmine 19) (x_x) */
    private static final ThreadLocal<Recursos> RECURSOS = ThreadLocal.withInitial(Recursos::new);

    private LuzSeedingGpu() {
    }

    /** Lectura VIGENTE del interruptor (landmine 18: nada de hornearlo en un static final). (o_-) */
    public static boolean encendido() {
        return Boolean.getBoolean(FLAG);
    }

    /** Lectura VIGENTE de la sonda. (o_-) */
    public static boolean sonda() {
        return Boolean.getBoolean(FLAG_SONDA);
    }

    /** Bandera ON, device vivo y sin fallo previo. (o_-) */
    public static boolean disponible() {
        return encendido() && !roto && OrganelliumGpuDevice.get().isAvailable();
    }

    /**
     * Entrada de un chunk: coordenadas (para reconstruir el blockPos en el llamador), el rango de
     * secciones del engine, las 5 tablas de altura y los nibbles VIEJOS de ese rango. (o_-)
     */
    public record Entrada(int chunkX, int chunkZ, int seccionBaja, int seccionAlta,
                          int[] fuentes, byte[] dlViejo) {

        public int secciones() {
            return seccionAlta - seccionBaja;
        }
    }

    /**
     * Salida por chunk. `dl` y `banderas` son arrays PROPIOS (no se reusan entre llamadas): el
     * llamador puede guardar el resultado sin que la siguiente siembra lo pise. (mu_mu)
     */
    public static final class Resultado {
        private final byte[] dl;
        private final byte[] banderas;
        private final byte[] hay;
        private final boolean[] escribe;
        private final int nSecciones;
        private final int seccionAlta;
        private final int chunkX;
        private final int chunkZ;

        Resultado(byte[] dl, byte[] banderas, byte[] hay, boolean[] escribe, int nSecciones,
                  int seccionAlta, int chunkX, int chunkZ) {
            this.dl = dl;
            this.banderas = banderas;
            this.hay = hay;
            this.escribe = escribe;
            this.nSecciones = nSecciones;
            this.seccionAlta = seccionAlta;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }

        public int nSecciones() {
            return nSecciones;
        }

        /** topSectionY del engine: la seccion `s` de la salida es `seccionAlta - 1 - s`. (o_-) */
        public int seccionAlta() {
            return seccionAlta;
        }

        public int chunkX() {
            return chunkX;
        }

        public int chunkZ() {
            return chunkZ;
        }

        /** Hay algo que escribir en la seccion: si no, vanilla ni materializa el DataLayer. (o_-) */
        public boolean escribe(int s) {
            return escribe[s];
        }

        /** La seccion lleva algun enqueue: si no, el llamador se ahorra el barrido de banderas. (o_-) */
        public boolean hayEnqueues(int s) {
            return hay[s] != 0;
        }

        /** Copia el DataLayer sembrado de la seccion a `destino` (2048 B). (^o^) */
        public void copiarSeccion(int s, byte[] destino) {
            System.arraycopy(dl, s * BYTES_SECCION, destino, 0, BYTES_SECCION);
        }

        /** Nivel de luz de cielo por celda (0..15). Es lo que compara el gate de paridad. (mu_mu) */
        public int nivel(int s, int relY, int rz, int rx) {
            int bi = s * BYTES_SECCION + (relY << 7) + (rz << 3) + (rx >> 1);
            int b = dl[bi] & 0xFF;
            return (b >> ((rx & 1) << 2)) & 15;
        }

        /**
         * Booleanos de enqueue de la celda: bit0 down (y == src), bit1 north (z-), bit2 south (z+),
         * bit3 west (x-), bit4 east (x+). 0 = la celda no se encola. (o_-)
         */
        public int bandera(int s, int relY, int rz, int rx) {
            return banderas[s * BYTES_BANDERAS_SECCION + (relY << 8) + (rz << 4) + rx] & 0xFF;
        }
    }

    /**
     * Alguna columna de la seccion tiene algo que sembrar (`src <= techo`). Misma condicion que el
     * camino CPU; vive aqui para que el llamador decida si merece la pena materializar el
     * DataLayer (la materializacion es el unico efecto colateral que el camino GPU podria anadir).
     * (o_-)
     */
    public static boolean escribe(int[] fuentes, int seccion, int seccionAlta) {
        int yTope = (seccionAlta - 1 - seccion) * 16 + 15;
        for (int i = 0; i < CELDAS; i++) {
            if (fuentes[i] <= yTope) {
                return true;
            }
        }
        return false;
    }

    /**
     * Traduce el byte de banderas al `entry` de la FIFO usando la API de VANILLA (unica fuente de
     * verdad del bit-packing). El orden de los bits esta escrito UNA vez aqui:
     * bit0 down (y == src), bit1 north (z-), bit2 south (z+), bit3 west (x-), bit4 east (x+).
     *
     * <p>El gate `lasBanderasDanElMismoEntryQueVanilla` compara este mapeo con la llamada directa
     * a {@code increaseSkySourceInDirections} para las 32 combinaciones: si alguien cambia el orden
     * de los bits en el kernel o aqui, el test lo dice. (o_O)</p>
     */
    public static long entrada(int banderas) {
        return net.minecraft.world.level.lighting.LightEngine.QueueEntry
                .increaseSkySourceInDirections(
                        (banderas & 1) != 0, (banderas & 2) != 0, (banderas & 4) != 0,
                        (banderas & 8) != 0, (banderas & 16) != 0);
    }

    /** Conveniencia de un chunk (el mixin hoy llama asi: lote = 1). (o_-) */
    public static Resultado sembrar(Entrada e) {
        Resultado[] r = sembrar(new Entrada[]{e});
        if (r == null || r.length == 0) {
            return null;
        }
        return r[0];
    }

    /**
     * Siembra un lote con UN despacho. Devuelve null ante cualquier fallo (el llamador usa el camino
     * CPU exacto); jamas devuelve secciones a medias. (o_O)
     */
    public static Resultado[] sembrar(Entrada[] lote) {
        if (lote == null) {
            return null;
        }
        if (lote.length == 0) {
            return new Resultado[0];
        }
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable() || roto) {
            return null;
        }
        if (lote.length > LOTE_MAX) {
            return null; // por encima del contrato: el llamador parte el lote (o_-)
        }
        int nChunks = lote.length;
        int nSecMax = 0;
        for (Entrada e : lote) {
            if (e == null || e.fuentes() == null || e.fuentes().length < FUENTES_POR_CHUNK) {
                return null;
            }
            int nSec = e.secciones();
            if (nSec <= 0 || nSec > SECCIONES_MAX) {
                return null;
            }
            if (e.dlViejo() == null || e.dlViejo().length != nSec * BYTES_SECCION) {
                return null;
            }
            nSecMax = Math.max(nSecMax, nSec);
        }
        long prog = programa(dev);
        if (prog == 0) {
            return null;
        }

        int totalDl = nChunks * nSecMax * BYTES_SECCION;
        int totalBan = nChunks * nSecMax * BYTES_BANDERAS_SECCION;
        int totalFuentes = nChunks * FUENTES_POR_CHUNK;
        boolean sonda = sonda();
        long t0 = sonda ? System.nanoTime() : 0L;
        Recursos r = RECURSOS.get();
        try {
            if (r.cola == 0) {
                r.cola = dev.colaHilo();
            }
            if (r.kernel == 0) {
                IntBuffer kErr = BufferUtils.createIntBuffer(1);
                long k = clCreateKernel(prog, "sembrar", kErr);
                if (k == 0 || kErr.get(0) != CL_SUCCESS) {
                    roto = true;
                    CAIDAS.incrementAndGet();
                    return null;
                }
                r.kernel = k;
            }

            // ---- buffers (crecen, se reusan) ----
            long flagsEntrada = (long) CL_MEM_READ_ONLY | (long) CL_MEM_ALLOC_HOST_PTR;
            r.bufFuentes = dimensionar(dev, r.bufFuentes, (long) totalFuentes * 4L, flagsEntrada);
            r.bufNsec = dimensionar(dev, r.bufNsec, (long) nChunks * 4L, flagsEntrada);
            r.bufAlta = dimensionar(dev, r.bufAlta, (long) nChunks * 4L, flagsEntrada);
            r.bufDl = dimensionar(dev, r.bufDl, totalDl, (long) CL_MEM_READ_WRITE);
            r.bufBanderas = dimensionar(dev, r.bufBanderas, totalBan, (long) CL_MEM_READ_WRITE);
            r.bufHay = dimensionar(dev, r.bufHay, (long) nChunks * nSecMax, (long) CL_MEM_READ_WRITE);
            if (r.bufFuentes == 0 || r.bufNsec == 0 || r.bufAlta == 0 || r.bufDl == 0
                    || r.bufBanderas == 0 || r.bufHay == 0) {
                CAIDAS.incrementAndGet();
                return null;
            }

            long tSubida = sonda ? System.nanoTime() : 0L;
            r.hostFuentes = subirInt(r.hostFuentes, aplanarFuentes(lote, r), totalFuentes);
            r.hostNsec = subirInt(r.hostNsec, nSecDe(lote, r), nChunks);
            r.hostAlta = subirInt(r.hostAlta, altaDe(lote, r), nChunks);
            if (!escribir(r.cola, r.bufFuentes, r.hostFuentes, (long) totalFuentes * 4L)
                    || !escribir(r.cola, r.bufNsec, r.hostNsec, (long) nChunks * 4L)
                    || !escribir(r.cola, r.bufAlta, r.hostAlta, (long) nChunks * 4L)
                    || !subirDl(r, lote, nSecMax, totalDl) || !subirHay(r, nChunks, nSecMax)) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }
            if (sonda) {
                NS_SUBIDA.addAndGet(System.nanoTime() - tSubida);
            }

            clSetKernelArg1p(r.kernel, 0, r.bufFuentes);
            clSetKernelArg1p(r.kernel, 1, r.bufDl);
            clSetKernelArg1p(r.kernel, 2, r.bufBanderas);
            clSetKernelArg1p(r.kernel, 3, r.bufHay);
            clSetKernelArg1p(r.kernel, 4, r.bufNsec);
            clSetKernelArg1p(r.kernel, 5, r.bufAlta);
            clSetKernelArg1i(r.kernel, 6, nSecMax);

            long tKernel = sonda ? System.nanoTime() : 0L;
            int items = nChunks * nSecMax * ITEMS_SECCION;
            if (!despachar(r, items)) {
                return null;
            }
            long tBajada = sonda ? System.nanoTime() : 0L;
            if (sonda) {
                NS_KERNEL.addAndGet(tBajada - tKernel);
            }

            if (r.bytesDl == null || r.bytesDl.length < totalDl) {
                r.bytesDl = new byte[totalDl];
            }
            if (r.bytesBan == null || r.bytesBan.length < totalBan) {
                r.bytesBan = new byte[totalBan];
            }
            byte[] dl = r.bytesDl;
            byte[] banderas = r.bytesBan;
            byte[] hay = new byte[nChunks * nSecMax];
            if (!bajar(r, r.bufDl, dl, totalDl) || !bajar(r, r.bufBanderas, banderas, totalBan)
                    || !bajar(r, r.bufHay, hay, nChunks * nSecMax)) {
                roto = true;
                CAIDAS.incrementAndGet();
                return null;
            }

            Resultado[] salida = new Resultado[nChunks];
            for (int c = 0; c < nChunks; c++) {
                Entrada e = lote[c];
                int nSec = e.secciones();
                int baseDl = c * nSecMax * BYTES_SECCION;
                int baseBan = c * nSecMax * BYTES_BANDERAS_SECCION;
                byte[] dlChunk = new byte[nSec * BYTES_SECCION];
                byte[] banChunk = new byte[nSec * BYTES_BANDERAS_SECCION];
                byte[] hayChunk = new byte[nSec];
                System.arraycopy(dl, baseDl, dlChunk, 0, dlChunk.length);
                System.arraycopy(banderas, baseBan, banChunk, 0, banChunk.length);
                System.arraycopy(hay, c * nSecMax, hayChunk, 0, nSec);
                boolean[] esc = new boolean[nSec];
                for (int s = 0; s < nSec; s++) {
                    esc[s] = escribe(e.fuentes(), s, e.seccionAlta());
                }
                salida[c] = new Resultado(dlChunk, banChunk, hayChunk, esc, nSec, e.seccionAlta(),
                        e.chunkX(), e.chunkZ());
            }

            LOTES.incrementAndGet();
            long antes = CHUNKS.getAndAdd(nChunks);
            if (sonda) {
                NS_BAJADA.addAndGet(System.nanoTime() - tBajada);
                NS_TOTAL.addAndGet(System.nanoTime() - t0);
                // Sonda: una linea cada ~256 chunks (con default 1 chunk/llamada no basta con
                // imprimir en la primera: los tramos medios serian el ruido del arranque). (o_-)
                if (antes / 256 != (antes + nChunks) / 256) {
                    LOGGER.info("[LuzSeedingGpu] {}", resumen());
                }
            }
            return salida;
        } catch (Throwable t) {
            roto = true;
            CAIDAS.incrementAndGet();
            return null;
        }
    }

    /** Nanos del tramo completo por lote (solo sonda). (o_-) */
    private static final AtomicLong NS_TOTAL = new AtomicLong();

    /** Resumen para el log de la sonda (una linea, sin tablas). (o_-) */
    public static String resumen() {
        long lotes = LOTES.get();
        long chunks = CHUNKS.get();
        String base = "luzSeedingGpu lotes=" + lotes + " chunks=" + chunks
                + " caidas=" + CAIDAS.get() + " sonda=" + (sonda() ? "on" : "off");
        if (!sonda() || chunks == 0) {
            return base;
        }
        long sub = NS_SUBIDA.get() / chunks / 1_000L;
        long ker = NS_KERNEL.get() / chunks / 1_000L;
        long baj = NS_BAJADA.get() / chunks / 1_000L;
        long tot = NS_TOTAL.get() / chunks / 1_000L;
        return base + " us/chunk subida=" + sub + " kernel=" + ker + " bajada=" + baj
                + " total=" + tot;
    }

    // ------------------------------------------------------------------ staging

    private static int[] aplanarFuentes(Entrada[] lote, Recursos r) {
        int total = lote.length * FUENTES_POR_CHUNK;
        if (r.intFuentes == null || r.intFuentes.length < total) {
            r.intFuentes = new int[total];
        }
        int pos = 0;
        for (Entrada e : lote) {
            System.arraycopy(e.fuentes(), 0, r.intFuentes, pos, FUENTES_POR_CHUNK);
            pos += FUENTES_POR_CHUNK;
        }
        return r.intFuentes;
    }

    private static int[] nSecDe(Entrada[] lote, Recursos r) {
        if (r.intNsec == null || r.intNsec.length < lote.length) {
            r.intNsec = new int[lote.length];
        }
        for (int i = 0; i < lote.length; i++) {
            r.intNsec[i] = lote[i].secciones();
        }
        return r.intNsec;
    }

    private static int[] altaDe(Entrada[] lote, Recursos r) {
        if (r.intAlta == null || r.intAlta.length < lote.length) {
            r.intAlta = new int[lote.length];
        }
        for (int i = 0; i < lote.length; i++) {
            r.intAlta[i] = lote[i].seccionAlta();
        }
        return r.intAlta;
    }

    /** Sube los DataLayer viejos: cada chunk ocupa nSecMax secciones (los huecos van a cero). (o_-) */
    private static boolean subirDl(Recursos r, Entrada[] lote, int nSecMax, int totalDl) {
        if (r.hostDl == null || r.hostDl.capacity() < totalDl) {
            r.hostDl = BufferUtils.createByteBuffer(totalDl);
        }
        r.hostDl.clear();
        r.hostDl.limit(totalDl);
        for (int c = 0; c < lote.length; c++) {
            Entrada e = lote[c];
            r.hostDl.position((c * nSecMax) * BYTES_SECCION);
            r.hostDl.put(e.dlViejo(), 0, e.secciones() * BYTES_SECCION);
        }
        r.hostDl.position(0);
        return escribir(r.cola, r.bufDl, r.hostDl, totalDl);
    }

    /** El flag `hay` nace a cero en cada llamada (si no, una seccion quedaria marcada para siempre). (o_-) */
    private static boolean subirHay(Recursos r, int nChunks, int nSecMax) {
        int total = nChunks * nSecMax;
        if (r.hostHay == null || r.hostHay.capacity() < total) {
            r.hostHay = BufferUtils.createByteBuffer(total);
        }
        r.hostHay.clear();
        r.hostHay.limit(total);
        for (int i = 0; i < total; i++) {
            r.hostHay.put(i, (byte) 0);
        }
        r.hostHay.position(0);
        return escribir(r.cola, r.bufHay, r.hostHay, total);
    }

    private static boolean escribir(long cola, long mem, ByteBuffer host, long bytes) {
        host.position(0);
        int e = clEnqueueWriteBuffer(cola, mem, false, 0, host, (PointerBuffer) null,
                (PointerBuffer) null);
        return e == CL_SUCCESS;
    }

    private static boolean bajar(Recursos r, long mem, byte[] destino, int bytes) {
        if (r.hostBajada == null || r.hostBajada.capacity() < bytes) {
            r.hostBajada = BufferUtils.createByteBuffer(bytes);
        }
        r.hostBajada.clear();
        r.hostBajada.limit(bytes);
        if (clEnqueueReadBuffer(r.cola, mem, true, 0, r.hostBajada, (PointerBuffer) null,
                (PointerBuffer) null) != CL_SUCCESS) {
            return false;
        }
        r.hostBajada.position(0);
        r.hostBajada.get(0, destino, 0, bytes);
        return true;
    }

    private static ByteBuffer subirInt(ByteBuffer buf, int[] datos, int n) {
        long bytes = (long) n * 4L;
        if (buf == null || buf.capacity() < bytes) {
            buf = BufferUtils.createByteBuffer((int) bytes);
        }
        buf.clear();
        buf.limit((int) bytes);
        IntBuffer vista = buf.asIntBuffer();
        vista.put(datos, 0, n);
        buf.position(0);
        return buf;
    }

    // ------------------------------------------------------------------ device

    /** Despacha con local size que DIVIDE el global (landmine 13: `null` deja elegir mal). (o_-) */
    private static boolean despachar(Recursos r, int n) {
        PointerBuffer gws = memCallocPointer(1);
        gws.put(0, n);
        int lws = lwsPara(n);
        PointerBuffer lwsBuf = lws > 0 ? memCallocPointer(1) : null;
        if (lwsBuf != null) {
            lwsBuf.put(0, lws);
        }
        int e = clEnqueueNDRangeKernel(r.cola, r.kernel, 1, (PointerBuffer) null, gws, lwsBuf,
                (PointerBuffer) null, (PointerBuffer) null);
        memFree(gws);
        if (lwsBuf != null) {
            memFree(lwsBuf);
        }
        if (e != CL_SUCCESS || clFinish(r.cola) != CL_SUCCESS) {
            roto = true;
            CAIDAS.incrementAndGet();
            return false;
        }
        return true;
    }

    /** Mayor multiplo de 2^k (16..128) que divide `n`; 0 si no hay (el driver decide). (mu_mu) */
    static int lwsPara(int n) {
        for (int k = 128; k >= 16; k >>= 1) {
            if (n % k == 0) {
                return k;
            }
        }
        return 0;
    }

    /** Ajusta el buffer a `bytes` (crece; nunca se encoge). (o_-) */
    private static long dimensionar(OrganelliumGpuDevice dev, long actual, long tam, long flags) {
        if (actual != 0 && tam <= Buf.tamano(actual)) {
            return actual;
        }
        if (actual != 0) {
            clReleaseMemObject(actual);
        }
        IntBuffer err = BufferUtils.createIntBuffer(1);
        long nuevo = clCreateBuffer(dev.context(), flags, tam, err);
        if (nuevo == 0 || err.get(0) != CL_SUCCESS) {
            return 0;
        }
        Buf.anotar(nuevo, tam);
        return nuevo;
    }

    /** Tamano anotado por buffer (LWJGL no lo expone): mapa minimo. (o_-) */
    private static final class Buf {
        private static final java.util.Map<Long, Long> TAMANOS = new java.util.concurrent.ConcurrentHashMap<>();

        static void anotar(long id, long tam) {
            TAMANOS.put(id, tam);
        }

        static long tamano(long id) {
            Long t = TAMANOS.get(id);
            return t == null ? 0L : t;
        }
    }

    /** Recursos por hilo de la mailbox de luz. (o_O) */
    private static final class Recursos {
        long cola;
        long kernel;
        long bufFuentes;
        long bufDl;
        long bufBanderas;
        long bufHay;
        long bufNsec;
        long bufAlta;
        ByteBuffer hostFuentes;
        ByteBuffer hostDl;
        ByteBuffer hostHay;
        ByteBuffer hostNsec;
        ByteBuffer hostAlta;
        ByteBuffer hostBajada;
        int[] intFuentes;
        int[] intNsec;
        int[] intAlta;
        byte[] bytesDl;
        byte[] bytesBan;
    }

    private static synchronized long programa(OrganelliumGpuDevice dev) {
        if (programa != 0) {
            return programa;
        }
        if (roto) {
            return 0;
        }
        try (var in = LuzSeedingGpu.class.getResourceAsStream(KERNEL)) {
            if (in == null) {
                roto = true;
                return 0;
            }
            String src = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            IntBuffer err = BufferUtils.createIntBuffer(1);
            long p = clCreateProgramWithSource(dev.context(), new CharSequence[]{src}, err);
            if (p == 0 || err.get(0) != CL_SUCCESS) {
                roto = true;
                return 0;
            }
            PointerBuffer devs = memCallocPointer(1);
            devs.put(0, dev.device());
            // fp32 = default del proyecto (regla de la casa), igual que carve.cl. (o_-)
            int build = clBuildProgram(p, devs, "-DREAL=float", null, 0);
            memFree(devs);
            if (build != CL_SUCCESS) {
                System.err.println("[luzGpu] clBuildProgram fallo err=" + build
                        + " log=" + logBuild(p, dev.device()));
                roto = true;
                return 0;
            }
            programa = p;
            return p;
        } catch (Throwable t) {
            roto = true;
            return 0;
        }
    }

    private static String logBuild(long prog, long device) {
        try {
            PointerBuffer tam = BufferUtils.createPointerBuffer(1);
            if (clGetProgramBuildInfo(prog, device, CL_PROGRAM_BUILD_LOG, (ByteBuffer) null, tam)
                    != CL_SUCCESS) {
                return "(sin log)";
            }
            int bytes = (int) tam.get(0);
            ByteBuffer buf = BufferUtils.createByteBuffer(Math.max(bytes, 1));
            if (clGetProgramBuildInfo(prog, device, CL_PROGRAM_BUILD_LOG, buf, null) != CL_SUCCESS) {
                return "(sin log)";
            }
            byte[] b = new byte[buf.remaining()];
            buf.get(b);
            return new String(b, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return "(log ilegible: " + t + ")";
        }
    }
}