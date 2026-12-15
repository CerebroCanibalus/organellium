// [DELTA] MEMORIA (2026-12-10) - EL MEDIDOR DE RAM: UNA FOTO ORGANIZADA CADA VENTANA.
//
// POR QUE EXISTE. "Usa 4 GB" no dice nada: el heap de Java incluye BASURA que el GC puede tirar, lo
// directo y lo nativo no, la VRAM es otro banco y la RSS es lo que el sistema cobra de verdad. Sin
// separar esas cuatro cosas no se sabe si hay que optimizar codigo, formato, GC o presupuesto de
// tarjeta. Este medidor publica:
//
//   [ram] 10.0s | heap uso=3.4G vivo=1.1G comp=4.0G max=8.0G | nonheap uso=180.0M comp=200.0M
//        | direct=120.0M(3000) mapped=32.0M(4) | gpu=655.0M/2048.0M host=130.0M | rss=4.9G
//        | duenos: lumina=786.0M lod=80.0M | hilos(MB/s): Render=12.3 Server=4.1
//
//   `uso`  = lo que el pool tiene ahora (incluye basura).
//   `vivo` = lo que queda tras el ultimo GC (`collectionUsage`, solo donde el JVM lo soporta): esta
//            es la cifra que decide si una estructura pesa de verdad o solo esta esperando GC.
//   `comp` = comprometido (lo que el JVM ya pidio al sistema); `max` = techo configurado.
//   `direct`/`mapped` = ByteBuffers fuera del heap, por tipo.
//   `gpu`/`host` = VRAM del device y memoria nativa de VMA (del segundo numero es el presupuesto).
//   `rss` = residente del proceso (lo que ve el sistema operativo).
//   `duenos` = nuestra parte, sumada por dominio desde `RegistroMemoria`.
//   `hilos` = tasa de allocacion (MB/s) de cada hilo, para saber QUIEN aloca.
//
// COSTE: una lectura de MXBeans y una de cada sumidero por ventana. Nada por frame. Lo que no se
// puede medir se escribe `?`, nunca 0. (^_^)
//
// ASCII puro.
package team.visceral.organellium.memoria;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;

/**
 * [DELTA] MEMORIA (2026-12-10) El medidor de RAM, por tipos y por dueno. (o_-)
 */
public final class MedidorMemoria {

    /** Cada cuanto se publica la linea (flag `organellium.memoria.cadaMs`, default 10 s). (o_-) */
    private static final long CADA_NS =
            Math.max(1000L, Long.getLong("organellium.memoria.cadaMs", 10_000L)) * 1_000_000L;

    /** Cuantos hilos se nombran en la linea corta. (o_-) */
    private static final int TOP_HILOS = 6;

    // La GPU la registra el cliente (`MemoriaGpu`): en el servidor no existe y se omite. (o_-)
    private static LongSupplier gpuDevice;
    private static LongSupplier gpuHost;
    private static LongSupplier gpuUso;
    private static LongSupplier gpuTope;

    private static long ultima;
    private static long ventana;
    private static long muestras;

    private static long picoHeap;
    private static long picoNonHeap;
    private static long picoGpu;

    /** Bytes alocados por hilo en la muestra anterior (delta entre ventanas). (o_-) */
    private static final Long2LongOpenHashMap HILO_ANTES = new Long2LongOpenHashMap();

    private MedidorMemoria() {
    }

    /**
     * El cliente registra aqui las lecturas de VRAM. Es un metodo y no un campo del nucleo porque el
     * vendor de Vulkan no existe en el servidor dedicado. (o_-)
     */
    public static synchronized void registrarGpu(LongSupplier device, LongSupplier host,
                                                 LongSupplier uso, LongSupplier tope) {
        gpuDevice = device;
        gpuHost = host;
        gpuUso = uso;
        gpuTope = tope;
    }

    /**
     * Se llama una vez por frame desde un hook que ya corre siempre. Devuelve la linea a publicar o
     * null si la ventana no vencio: el que llama decide donde escribirla. (o_-)
     */
    public static String tick() {
        long ahora = System.nanoTime();
        if (ultima == 0L) {
            ultima = ahora;
            ventana = ahora;
            return null;
        }
        if (ahora - ultima < CADA_NS) {
            return null;
        }
        ultima = ahora;
        Muestra m = muestrear(ahora);
        return resumen(m);
    }

    /**
     * El informe completo AHORA (lo usa el comando): la linea corta y el desglose por pool, buffer,
     * sumidero e hilo. No esta limitado por la ventana.
     */
    public static synchronized List<String> informe() {
        Muestra m = muestrear(System.nanoTime());
        List<String> ls = new ArrayList<>(8 + m.pools.size() + m.buffers.size()
                + m.sumideros.size() + m.hilos.size());
        ls.add(resumen(m));
        for (String p : m.pools) {
            ls.add("[ram] pool " + p);
        }
        for (String b : m.buffers) {
            ls.add("[ram] buffer " + b);
        }
        if (m.gpuUso >= 0 || m.gpuDevice >= 0) {
            ls.add("[ram] gpu device=" + FormatoMemoria.bytes(m.gpuDevice)
                    + " host=" + FormatoMemoria.bytes(m.gpuHost)
                    + " uso=" + FormatoMemoria.bytes(m.gpuUso)
                    + " presupuesto=" + FormatoMemoria.bytes(m.gpuTope));
        }
        ls.add("[ram] rss=" + FormatoMemoria.bytes(m.rss));
        for (Entrada e : m.sumideros) {
            ls.add("[ram] " + FormatoMemoria.entrada(e));
        }
        for (HiloTasa h : m.hilos) {
            ls.add(String.format(Locale.ROOT, "[ram] hilo \"%s\" %.2f MB/s", h.nombre(), h.mbps()));
        }
        ls.add("[ram] picos: heap=" + FormatoMemoria.bytes(picoHeap)
                + " nonheap=" + FormatoMemoria.bytes(picoNonHeap)
                + " gpu=" + FormatoMemoria.bytes(picoGpu)
                + " muestras=" + muestras);
        return ls;
    }

    /** Para tests y para el banco: olvida ventanas y picos. (o_-) */
    static synchronized void reiniciar() {
        ultima = 0L;
        ventana = 0L;
        muestras = 0L;
        picoHeap = 0L;
        picoNonHeap = 0L;
        picoGpu = 0L;
        HILO_ANTES.clear();
    }

    // ------------------------------------------------------------------ muestreo

    /** Una foto de todo, ya leida. (o_-) */
    private static final class Muestra {
        MemoryUsage heap;
        MemoryUsage nonHeap;
        long heapVivo = -1L;
        final List<String> pools = new ArrayList<>();
        final List<String> buffers = new ArrayList<>();
        long gpuDevice = -1L;
        long gpuHost = -1L;
        long gpuUso = -1L;
        long gpuTope = -1L;
        long rss = -1L;
        List<Entrada> sumideros = List.of();
        final List<HiloTasa> hilos = new ArrayList<>();
        double segundos;
    }

    /** Tasa de allocacion de un hilo en la ventana. (o_-) */
    private record HiloTasa(String nombre, double mbps) {
    }

    private static Muestra muestrear(long ahora) {
        Muestra m = new Muestra();
        m.segundos = ventana == 0L ? 0.0 : (ahora - ventana) / 1_000_000_000.0;
        ventana = ahora;
        muestras++;

        // --- heap / nonheap, con la distincion que importa: usado != vivo. (o_-)
        MemoryMXBean mx = ManagementFactory.getMemoryMXBean();
        m.heap = mx.getHeapMemoryUsage();
        m.nonHeap = mx.getNonHeapMemoryUsage();
        picoHeap = Math.max(picoHeap, m.heap.getUsed());
        picoNonHeap = Math.max(picoNonHeap, m.nonHeap.getUsed());

        long vivo = 0L;
        boolean hayVivo = false;
        for (MemoryPoolMXBean p : ManagementFactory.getMemoryPoolMXBeans()) {
            MemoryUsage u = p.getUsage();
            if (u == null) {
                continue;
            }
            MemoryUsage c = null;
            try {
                c = p.getCollectionUsage();
            } catch (UnsupportedOperationException e) {
                c = null;   // el pool no publica el uso tras GC (o_-)
            }
            String tipo = p.getType() == MemoryType.HEAP ? "heap" : "nonheap";
            m.pools.add(String.format(Locale.ROOT,
                    "\"%s\" %s uso=%s%s comp=%s max=%s",
                    p.getName(), tipo,
                    FormatoMemoria.bytes(u.getUsed()),
                    c == null ? "" : (" vivo=" + FormatoMemoria.bytes(c.getUsed())),
                    FormatoMemoria.bytes(u.getCommitted()),
                    FormatoMemoria.bytes(u.getMax())));
            if (p.getType() == MemoryType.HEAP && c != null) {
                vivo += c.getUsed();
                hayVivo = true;
            }
        }
        if (hayVivo) {
            m.heapVivo = vivo;
        }

        // --- memoria directa y mapeada (fuera del heap, pero del JVM). (o_-)
        for (BufferPoolMXBean b : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            m.buffers.add(String.format(Locale.ROOT, "%s=%s(%d)",
                    b.getName().replace(' ', '_'),
                    FormatoMemoria.bytes(b.getMemoryUsed()), b.getCount()));
        }

        // --- VRAM y nativa de VMA (solo si el cliente las registro). (o_-)
        m.gpuDevice = leer(gpuDevice);
        m.gpuHost = leer(gpuHost);
        m.gpuUso = leer(gpuUso);
        m.gpuTope = leer(gpuTope);
        picoGpu = Math.max(picoGpu, m.gpuDevice);

        // --- RSS del proceso. (o_-)
        m.rss = MemoriaRss.leer();

        // --- nuestros sumideros, por dueno. (o_-)
        m.sumideros = RegistroMemoria.instantanea();

        // --- quien aloca: delta de bytes por hilo desde la muestra anterior. (o_-)
        medirHilos(m);

        return m;
    }

    private static long leer(LongSupplier s) {
        if (s == null) {
            return -1L;
        }
        try {
            return Math.max(0L, s.getAsLong());
        } catch (Throwable t) {
            return -1L;   // un gauge roto se declara, no tumba el medidor (x_x)
        }
    }

    private static void medirHilos(Muestra m) {
        ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
        if (!(tmx instanceof com.sun.management.ThreadMXBean sun)
                || !sun.isThreadAllocatedMemorySupported() || m.segundos <= 0.0) {
            return;
        }
        try {
            sun.setThreadAllocatedMemoryEnabled(true);
            long[] ids = tmx.getAllThreadIds();
            long[] ahora = sun.getThreadAllocatedBytes(ids);
            ThreadInfo[] info = tmx.getThreadInfo(ids, 0);

            long[] delta = new long[ids.length];
            String[] nombre = new String[ids.length];
            for (int i = 0; i < ids.length; i++) {
                long antes = HILO_ANTES.getOrDefault(ids[i], -1L);
                delta[i] = antes < 0L ? 0L : ahora[i] - antes;
                nombre[i] = info[i] == null ? ("hilo-" + ids[i]) : info[i].getThreadName();
            }
            HILO_ANTES.clear();
            for (int i = 0; i < ids.length; i++) {
                HILO_ANTES.put(ids[i], ahora[i]);
            }

            // Los TOP_HILOS mayores por insercion en un array ya ordenado de mayor a menor. (o_-)
            int cupo = Math.min(TOP_HILOS, ids.length);
            int[] top = new int[cupo];
            int usados = 0;
            for (int i = 0; i < delta.length; i++) {
                if (delta[i] <= 0L) {
                    continue;
                }
                if (usados == cupo && delta[i] <= delta[top[cupo - 1]]) {
                    continue;   // no entra ni en el ultimo puesto (o_-)
                }
                int pos = usados < cupo ? usados : cupo - 1;
                while (pos > 0 && delta[top[pos - 1]] < delta[i]) {
                    top[pos] = top[pos - 1];
                    pos--;
                }
                top[pos] = i;
                if (usados < cupo) {
                    usados++;
                }
            }
            for (int k = 0; k < usados; k++) {
                int i = top[k];
                m.hilos.add(new HiloTasa(recortar(nombre[i]),
                        delta[i] / m.segundos / (1024.0 * 1024.0)));
            }
        } catch (Throwable t) {
            // Sin memoria por hilo soportada: el informe simplemente no trae esa seccion. (x_x)
        }
    }

    private static String recortar(String s) {
        return s.length() <= 24 ? s : s.substring(0, 23) + "~";
    }

    // ------------------------------------------------------------------ formato

    /** La linea corta: una sola, para el log periodico. (o_-) */
    private static String resumen(Muestra m) {
        StringBuilder sb = new StringBuilder(256);
        sb.append(String.format(Locale.ROOT, "[ram] %.1fs", m.segundos));
        if (m.heap != null) {
            sb.append(" | heap uso=").append(FormatoMemoria.bytes(m.heap.getUsed()));
            if (m.heapVivo >= 0) {
                sb.append(" vivo=").append(FormatoMemoria.bytes(m.heapVivo));
            }
            sb.append(" comp=").append(FormatoMemoria.bytes(m.heap.getCommitted()))
                    .append(" max=").append(FormatoMemoria.bytes(m.heap.getMax()));
        }
        if (m.nonHeap != null) {
            sb.append(" | nonheap uso=").append(FormatoMemoria.bytes(m.nonHeap.getUsed()))
                    .append(" comp=").append(FormatoMemoria.bytes(m.nonHeap.getCommitted()));
        }
        if (!m.buffers.isEmpty()) {
            sb.append(" |");
            for (String b : m.buffers) {
                sb.append(' ').append(b);
            }
        }
        if (m.gpuDevice >= 0 || m.gpuUso >= 0) {
            sb.append(" | gpu=").append(FormatoMemoria.bytes(m.gpuDevice));
            if (m.gpuUso >= 0 || m.gpuTope > 0) {
                sb.append(" vma=").append(FormatoMemoria.bytes(m.gpuUso))
                        .append('/').append(FormatoMemoria.bytes(m.gpuTope));
            }
            if (m.gpuHost >= 0) {
                sb.append(" host=").append(FormatoMemoria.bytes(m.gpuHost));
            }
        }
        if (m.rss >= 0) {
            sb.append(" | rss=").append(FormatoMemoria.bytes(m.rss));
        }
        sb.append(" | atlas: ")
                .append(team.visceral.organellium.render.lighting.OrganelliumField.residenciaResumen());
        String duenos = FormatoMemoria.resumenPorDominio(m.sumideros);
        if (!duenos.isEmpty()) {
            sb.append(" | duenos: ").append(duenos);
        }
        if (!m.hilos.isEmpty()) {
            sb.append(" | hilos(MB/s):");
            for (HiloTasa h : m.hilos) {
                sb.append(String.format(Locale.ROOT, " %s=%.1f", h.nombre(), h.mbps()));
            }
        }
        return sb.toString();
    }
}
