// [DELTA] CULLING 2.0 (2026-12-20) - F0: la sonda `[cull]` (contadores por dominio + piezas).
package net.vulkanmod.render.culling;

import net.vulkanmod.Initializer;

/**
 * [DELTA] CULLING 2.0 (2026-12-20) - Sonda `[cull]`.
 *
 * <p>Una linea cada ~3 s con contadores CRUDOS de la ventana (no promedios de promedios) y las
 * piezas de tiempo del hilo de render. La sonda no decide nada; los gates leen los contadores y
 * el `png_diff` con camara fija. (o_O)</p>
 *
 * <p>Con {@code organellium.cull.log=false} todas las ramas son `static final` y el JIT las
 * pliega: coste cero. (o_-)</p>
 */
public final class CullProbe {

    public static final boolean ON = CullFlags.LOG;

    /** Piezas medidas dentro del frame (ns). (o_-) */
    public static final int GRAFO = 0;
    public static final int FRUSTUM = 1;
    public static final int CMD = 2;
    public static final int SOMBRAS = 3;
    // [DELTA] LUMINA PERF (2026-12-21): piezas INTERNAS del grafo. `GRAFO` sigue siendo el todo y
    // estas lo parten: `LANZAR` (snapshot + submit en update), `APLICA` (applyAsyncResult en
    // frameTick), `PROG` (scheduleRebuilds + retryPendingRebuilds), `FRUSTUM` (octree del frustum).
    // Son subconjuntos: no se suman dos veces al leer. (o_-)
    public static final int LANZAR = 4;
    public static final int APLICA = 5;
    public static final int PROG = 6;
    // [DELTA] LUMINA PERF (2026-12-21): `APLICA_LOOPS` = los recorridos de `applyAsyncResult`
    // (visitados + visible + BE + dirty). El resto de `aplicar` se lee como diferencia. (o_-)
    public static final int APLICA_LOOPS = 7;
    /** [DELTA] LUMINA PERF (2026-12-21): subconjunto de `PROG` = solo `scheduleRebuilds` (retry = prog - esto). (o_-) */
    public static final int PROG_SCHED = 8;
    /** [DELTA] LUMINA PERF (2026-12-21): subconjunto de `APLICA_LOOPS` = solo el bucle de visitados. (o_-) */
    public static final int APLICA_VISIT = 9;
    public static final int PIEZAS = 10;

    private static final long CADA_NS = Math.max(500L, Long.getLong("organellium.cull.cadaMs", 3000L))
            * 1_000_000L;

    private static final long[] ACUM = new long[PIEZAS];
    private static final long[] SUMA = new long[PIEZAS];
    private static final long[] PICO = new long[PIEZAS];
    private static long ventana;
    private static long frames;
    private static long ventanaInicio;
    private static long ultimoFrameNs;

    // grafo
    private static long gVisitadas, gFrustum, gNiebla, gDireccion, gDesconocidas, gVisibles,
            gBloqueadas, gReuso;
    // oclusion
    private static long oProbadas, oOcultas;
    private static int oEdadMax;
    private static boolean oActiva;
    private static boolean hizGpu;
    // comandos
    private static long cmdCapas, cmdTotal, cmdCacheHits, cmdCacheMiss;
    // entidades
    private static long eTesteadas, eFrustum, eSeccion, eHiz;
    // block entities
    private static long bTesteados, bFrustum, bDistancia, bHiz;
    // particulas
    private static long pVivas, pDibujadas, pAdd, pFrame;
    // sombras
    private static long sSecciones, sCasters, sRebuilds, sFuera;
    // salud
    private static long resets, rebuildsEncolados;
    private static long sumaPend, sumaRb;
    private static int geomVerInicio = -1;
    // contexto
    private static String shader = "gpu";
    private static int vista;
    private static int pausa;

    private CullProbe() {
    }

    public static long t() {
        return ON ? System.nanoTime() : 0L;
    }

    public static void suma(int pieza, long t0) {
        if (ON && t0 != 0L) {
            ACUM[pieza] += System.nanoTime() - t0;
        }
    }

    /** Cierre de frame (una vez por frame del render thread). (o_-) */
    public static void frame() {
        if (!ON) {
            return;
        }
        long ahora = System.nanoTime();
        if (ventanaInicio == 0L) {
            ventanaInicio = ahora;
            ventana = ahora;
            ultimoFrameNs = ahora;
        }
        if (ultimoFrameNs != 0L && ahora - ultimoFrameNs > 1_000_000_000L) {
            // pausa larga (menu/minimizado): no es un frame, reinicia agregados. (o_-)
            ventanaInicio = ahora;
            ventana = ahora;
            ultimoFrameNs = ahora;
            frames = 0;
            java.util.Arrays.fill(SUMA, 0L);
            java.util.Arrays.fill(PICO, 0L);
            java.util.Arrays.fill(ACUM, 0L);
            return;
        }
        ultimoFrameNs = ahora;
        frames++;
        for (int i = 0; i < PIEZAS; i++) {
            SUMA[i] += ACUM[i];
            if (ACUM[i] > PICO[i]) {
                PICO[i] = ACUM[i];
            }
            ACUM[i] = 0L;
        }
        if (ahora - ventana >= CADA_NS) {
            publicar(ahora);
        }
    }

    private static void publicar(long ahora) {
        double seg = Math.max(0.001, (ahora - ventana) / 1_000_000_000.0);
        double inv = frames == 0 ? 0.0 : 1.0 / frames;
        int geomAhora = net.vulkanmod.render.chunk.WorldRenderer.getGeometryVersion();
        long geomDelta = geomVerInicio < 0 ? 0 : (geomAhora - geomVerInicio) & 0xFFFFFFFFL;
        geomVerInicio = geomAhora;

        Initializer.LOGGER.info(
                "[cull] {}s frames={} | grafo={} frustum={} cmd={} sombras={} ms (pico {} {} {} {}) | "
                        + "grafo_piezas: lanzar={} aplicar={} recorrido={} visitados={} prog={} sched={} frustum={} "
                        + "(pico {} {} {} {} {} {} {}) | "
                        + "grafo: visitadas={} frustum={} niebla={} direccion={} desconocidas={} "
                        + "visibles={} bloqueadas={} reuso={} | ocl: activa={} probadas={} ocultas={} "
                        + "edad={} hiz_gpu={} | cmd: capas={} total={} hit={} miss={} | ent: test={} frustum={} "
                        + "seccion={} hiz={} | be: test={} frustum={} distancia={} hiz={} | part: "
                        + "vivas={} dibujadas={} add={} frame={} | sombras: secciones={} casters={} "
                        + "rebuilds={} fuera={} | colas: rb_media={} pend_media={} | salud: resets={} rebuilds_encolados={} geom_ver/s={} | "
                        + "shader={} vista={} pausa={}",
                String.format("%.1f", seg), frames,
                ms(SUMA[GRAFO] * inv), ms(SUMA[FRUSTUM] * inv), ms(SUMA[CMD] * inv), ms(SUMA[SOMBRAS] * inv),
                ms(PICO[GRAFO]), ms(PICO[FRUSTUM]), ms(PICO[CMD]), ms(PICO[SOMBRAS]),
                ms(SUMA[LANZAR] * inv), ms(SUMA[APLICA] * inv), ms(SUMA[APLICA_LOOPS] * inv),
                ms(SUMA[APLICA_VISIT] * inv), ms(SUMA[PROG] * inv), ms(SUMA[PROG_SCHED] * inv),
                ms(SUMA[FRUSTUM] * inv),
                ms(PICO[LANZAR]), ms(PICO[APLICA]), ms(PICO[APLICA_LOOPS]), ms(PICO[APLICA_VISIT]),
                ms(PICO[PROG]), ms(PICO[PROG_SCHED]), ms(PICO[FRUSTUM]),
                gVisitadas, gFrustum, gNiebla, gDireccion, gDesconocidas, gVisibles, gBloqueadas, gReuso,
                oActiva, oProbadas, oOcultas, oEdadMax, hizGpu,
                cmdCapas, cmdTotal, cmdCacheHits, cmdCacheMiss,
                eTesteadas, eFrustum, eSeccion, eHiz,
                bTesteados, bFrustum, bDistancia, bHiz,
                pVivas, pDibujadas, pAdd, pFrame,
                sSecciones, sCasters, sRebuilds, sFuera,
                frames == 0 ? 0L : sumaRb / frames, frames == 0 ? 0L : sumaPend / frames,
                resets, rebuildsEncolados, geomDelta,
                shader, vista, pausa);

        gVisitadas = gFrustum = gNiebla = gDireccion = gDesconocidas = gVisibles = 0;
        gBloqueadas = gReuso = 0;
        oProbadas = oOcultas = 0;
        oEdadMax = 0;
        cmdCapas = cmdTotal = cmdCacheHits = cmdCacheMiss = 0;
        eTesteadas = eFrustum = eSeccion = eHiz = 0;
        bTesteados = bFrustum = bDistancia = bHiz = 0;
        pVivas = pDibujadas = pAdd = pFrame = 0;
        sSecciones = sCasters = sRebuilds = sFuera = 0;
        sumaPend = sumaRb = 0;
        resets = rebuildsEncolados = 0;

        frames = 0;
        ventana = ahora;
        java.util.Arrays.fill(SUMA, 0L);
        java.util.Arrays.fill(PICO, 0L);
    }

    private static String ms(double ns) {
        return String.format("%.2f", ns / 1_000_000.0);
    }

    // ---- Contadores (todos no-op con ON=false). (o_-)
    public static void grafoVisitada() { if (ON) gVisitadas++; }
    public static void grafoFrustum() { if (ON) gFrustum++; }
    public static void grafoNiebla() { if (ON) gNiebla++; }
    public static void grafoDireccion() { if (ON) gDireccion++; }
    public static void grafoDesconocida() { if (ON) gDesconocidas++; }
    public static void grafoVisible() { if (ON) gVisibles++; }
    public static void grafoBloqueada() { if (ON) gBloqueadas++; }
    public static void grafoReuso() { if (ON) gReuso++; }
    public static void grafoResumen(int visitadas, int frustum, int niebla, int direccion,
                                    int desconocidas, int bloqueadas) {
        if (ON) {
            gVisitadas += visitadas;
            gFrustum += frustum;
            gNiebla += niebla;
            gDireccion += direccion;
            gDesconocidas += desconocidas;
            gBloqueadas += bloqueadas;
        }
    }

    public static void hizGpu(boolean activo) {
        if (ON) hizGpu = activo;
    }

    public static void oclusion(boolean activa, int probadas, int ocultas, int edad) {
        if (ON) {
            oActiva = activa;
            oProbadas += probadas;
            oOcultas += ocultas;
            if (edad > oEdadMax) oEdadMax = edad;
        }
    }

    public static void comando(int capas, int total) {
        if (ON) { cmdCapas += capas; cmdTotal += total; }
    }

    public static void cache(boolean hit) {
        if (ON) { if (hit) cmdCacheHits++; else cmdCacheMiss++; }
    }

    public static void entidad(boolean frustum, boolean seccion, boolean hiz) {
        if (ON) {
            eTesteadas++;
            if (frustum) eFrustum++;
            if (seccion) eSeccion++;
            if (hiz) eHiz++;
        }
    }

    public static void blockEntity(boolean frustum, boolean distancia, boolean hiz) {
        if (ON) {
            bTesteados++;
            if (frustum) bFrustum++;
            if (distancia) bDistancia++;
            if (hiz) bHiz++;
        }
    }

    public static void particulaViva() { if (ON) pVivas++; }
    public static void particulaDibujada() { if (ON) pDibujadas++; }
    public static void particulaAdd(boolean descartada) { if (ON) { pAdd++; if (descartada) pFrame++; } }
    public static void particulaFrame(boolean descartada) { if (ON) { pDibujadas++; if (descartada) pFrame++; } }
    public static void particulaDescartadaFrame() { if (ON) pFrame++; }
    public static void particulaDibujadaFrame() { if (ON) pDibujadas++; }

    public static void sombras(int secciones, int casters, boolean rebuild) {
        if (ON) {
            sSecciones += secciones;
            sCasters += casters;
            if (rebuild) sRebuilds++;
        }
    }

    public static void reset() { if (ON) resets++; }
    public static void rebuildEncolado() { if (ON) rebuildsEncolados++; }
    /** [DELTA] LUMINA PERF (2026-12-21): tamanos de las colas del grafo al cierre de `frameTick`. (o_-) */
    public static void colas(int rb, int pend) {
        if (ON) { sumaRb += rb; sumaPend += pend; }
    }
    public static void sombrasFuera() { if (ON) sFuera++; }

    public static void contexto(String shaderModo, int vistaChunks, int pausaMilis) {
        if (ON) {
            shader = shaderModo;
            vista = vistaChunks;
            pausa = pausaMilis;
        }
    }

    /** Formato puro de una linea de contadores (lo usa el test). (o_-) */
    public static String formatoLinea(long visitadas, long visibles, long ocultas, String shaderModo) {
        return String.format("visitadas=%d visibles=%d ocultas=%d shader=%s",
                visitadas, visibles, ocultas, shaderModo);
    }

    // Accesores para tests. (o_-)
    static long[] sumasParaTest() {
        return SUMA.clone();
    }

    static long visitadasParaTest() {
        return gVisitadas;
    }

    static void limpiarParaTest() {
        gVisitadas = gFrustum = gNiebla = gDireccion = gDesconocidas = gVisibles = 0;
        gBloqueadas = gReuso = 0;
        oProbadas = oOcultas = 0;
        oEdadMax = 0;
        eTesteadas = eFrustum = eSeccion = eHiz = 0;
        pAdd = pFrame = 0;
        resets = rebuildsEncolados = 0;
        ventana = 0L;
        ventanaInicio = 0L;
        ultimoFrameNs = 0L;
        frames = 0;
        java.util.Arrays.fill(SUMA, 0L);
        java.util.Arrays.fill(PICO, 0L);
        java.util.Arrays.fill(ACUM, 0L);
    }
}
